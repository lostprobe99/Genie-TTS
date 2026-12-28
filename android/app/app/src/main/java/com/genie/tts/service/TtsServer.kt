package com.genie.tts.service

import com.genie.tts.core.LogLevel
import com.genie.tts.core.LogModule
import com.genie.tts.core.failureLog
import com.genie.tts.core.httpFailure
import com.genie.tts.speech.SynthesisCancelled
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 启动合成：`emit` 在推理车道回调。
 * 返回的 Future 在整段合成结束或失败时完成；调用方应在另一侧写 socket（web tts 的 generator 角色）。
 */
internal fun interface TtsSpeaker {
    fun start(request: TtsRequest, stop: () -> Boolean, emit: (String, FloatArray) -> Unit): Future<*>
}

internal fun interface ServerLog {
    fun write(level: LogLevel, module: LogModule, message: String, error: Throwable?)
}

private operator fun ServerLog.invoke(level: LogLevel, module: LogModule, message: String, error: Throwable? = null) =
    write(level, module, message, error)

/** 共享断连探测登记的一路连接。 */
private class WatchedClient(
    val socket: Socket,
    val input: InputStream,
    val cancelled: AtomicBoolean,
)

internal class TtsServer(
    private val port: Int,
    private val characters: () -> Map<String, Int>,
    private val speaker: TtsSpeaker,
    private val log: ServerLog = ServerLog { _, _, _, _ -> },
    private val onCall: (Boolean, Double) -> Unit = { _, _ -> },
) {
    private var socket: ServerSocket? = null
    private var loop: Thread? = null
    private var probe: Thread? = null

    @Volatile
    private var stopRequested = false

    // 并发连接上限：超出直接回 503，防线程爆炸
    private val slots = Semaphore(MAX_CONNECTIONS)

    // 在跑的连接，stop 时逐个关闭以解除写阻塞
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    // 共享断连探测：代替每连接一条 watch 线程
    private val watched = ConcurrentHashMap.newKeySet<WatchedClient>()

    fun start() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        socket = server
        stopRequested = false
        loop = thread(name = "genie-http", isDaemon = true) { acceptLoop(server) }
        probe = thread(name = "genie-http-probe", isDaemon = true) { probeLoop() }
    }

    fun localPort(): Int = socket?.localPort ?: port

    fun stop() {
        stopRequested = true
        socket?.close()
        clients.forEach { client ->
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
        watched.forEach { it.cancelled.set(true) }
        loop?.join(5000)
        probe?.join(2000)
        loop = null
        probe = null
        socket = null
        clients.clear()
        watched.clear()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!stopRequested) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            if (!slots.tryAcquire()) {
                reject(client)
                continue
            }
            thread(name = "genie-http-conn", isDaemon = true) {
                try {
                    clients.add(client)
                    handle(client)
                } catch (_: Exception) {
                } finally {
                    clients.remove(client)
                    slots.release()
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    /**
     * 轮询各连接输入端：短超时 read，EOF/异常则置 cancelled。
     * 对应 web tts 里 generator 侧的 `request.is_disconnected()`。
     */
    private fun probeLoop() {
        while (!stopRequested) {
            val snapshot = watched.toList()
            if (snapshot.isEmpty()) {
                try {
                    Thread.sleep(PROBE_IDLE_MS)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            for (watch in snapshot) {
                if (watch.cancelled.get() || stopRequested) continue
                val client = watch.socket
                if (client.isClosed || !client.isConnected) {
                    watch.cancelled.set(true)
                    continue
                }
                val previous = try {
                    client.soTimeout
                } catch (_: Exception) {
                    watch.cancelled.set(true)
                    continue
                }
                try {
                    client.soTimeout = PROBE_TIMEOUT_MS
                    val value = watch.input.read()
                    if (value < 0) watch.cancelled.set(true)
                } catch (_: SocketTimeoutException) {
                    // 仍连着
                } catch (_: Exception) {
                    watch.cancelled.set(true)
                } finally {
                    try {
                        client.soTimeout = previous
                    } catch (_: Exception) {
                    }
                }
            }
            try {
                Thread.sleep(PROBE_IDLE_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun reject(client: Socket) {
        val host = client.inetAddress?.hostAddress ?: "?"
        log(LogLevel.WARN, LogModule.WEB, "对端=$host 503 服务忙 拒绝")
        try {
            client.soTimeout = 15_000
            writeText(client.getOutputStream(), 503, "Server is busy")
        } catch (_: Exception) {
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handle(client: Socket) {
        val host = client.inetAddress?.hostAddress ?: "?"
        client.soTimeout = 15_000
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val head = readHeaders(input)
        val lines = head.split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty().split(" ")
        val method = requestLine.getOrNull(0).orEmpty()
        val path = requestLine.getOrNull(1).orEmpty().substringBefore("?")
        if (method != "POST") {
            log(LogLevel.ERROR, LogModule.WEB, "对端=$host ${method.ifBlank { "请求" }} $path 405")
            writeText(output, 405, "Method Not Allowed")
            return
        }
        if (path != "/tts") {
            log(LogLevel.ERROR, LogModule.WEB, "对端=$host $method $path 404")
            writeText(output, 404, "Not Found")
            return
        }
        val length = contentLength(lines)
        if (length !in 0..MAX_BODY) {
            log(LogLevel.ERROR, LogModule.WEB, "对端=$host 正文长度不对")
            writeText(output, 400, "Text is required")
            onCall(true, 0.0)
            return
        }
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) break
            read += n
        }
        val request = try {
            TtsProtocol.parseBody(String(body, 0, read, Charsets.UTF_8))
        } catch (error: TtsException) {
            log(LogLevel.ERROR, LogModule.WEB, "对端=$host ${error.status} ${error.message}")
            writeText(output, error.status, error.message ?: "Text is required")
            onCall(true, 0.0)
            return
        }
        val sampleRate = characters()[request.characterName]
        if (sampleRate == null) {
            log(LogLevel.ERROR, LogModule.WEB, "对端=$host 404 character '${request.characterName}' not found")
            writeText(output, 404, "character '${request.characterName}' not found")
            onCall(true, 0.0)
            return
        }
        val begun = System.nanoTime()
        log(
            LogLevel.INFO,
            LogModule.WEB,
            requestLogLine(
                host,
                request.characterName,
                request.splitSentence,
                request.text.length,
                preview(request.text),
            ),
        )
        client.soTimeout = 0
        val cancelled = AtomicBoolean(false)
        val watch = WatchedClient(client, input, cancelled)
        watched.add(watch)

        // 推理线程只往队列塞 PCM；conn 本线程当写端（对齐 web tts_async + generator）
        val writes = ArrayBlockingQueue<ByteArray>(WRITE_QUEUE)
        val sentBytes = AtomicLong(0)
        val sendFailed = AtomicBoolean(false)
        val synthError = AtomicReference<Throwable?>(null)
        val statsLock = Any()
        var sendBegun = 0L
        var headerWritten = false
        var count = 0
        var previousAudioMs: Double? = null
        var totalAudioMs = 0.0
        var mark = begun
        var failed: String? = null
        var failure: Throwable? = null
        var synth: Future<*>? = null
        try {
            val job = speaker.start(request, { cancelled.get() || stopRequested }) { sentence, samples ->
                synchronized(statsLock) {
                    val now = System.nanoTime()
                    val synthMs = (now - mark) / 1_000_000.0
                    mark = now
                    if (cancelled.get() || stopRequested) throw SynthesisCancelled()
                    val audioMs = if (sampleRate <= 0) 0.0 else samples.size * 1000.0 / sampleRate
                    count += 1
                    totalAudioMs += audioMs
                    val line = segmentLine(count, synthMs, audioMs, previousAudioMs, sentence)
                    previousAudioMs = audioMs
                    log(line.level, LogModule.SPEECH, line.text)
                }
                if (!writes.offer(TtsProtocol.pcm16(samples), WRITE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    throw SynthesisCancelled()
                }
            }
            synth = job
            // conn 写循环：先等块，有首块再写 WAV 头（失败尚可回文本状态码）
            while (true) {
                if (cancelled.get() || stopRequested) {
                    failed = "客户端断开"
                    break
                }
                val chunk = writes.poll(WRITE_POLL_MS, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    if (!headerWritten) {
                        sendBegun = System.nanoTime()
                        sentBytes.addAndGet(TtsProtocol.wavHeader(sampleRate).size.toLong())
                        writeWavStart(output, sampleRate)
                        headerWritten = true
                    }
                    try {
                        output.write(chunk)
                        output.flush()
                        sentBytes.addAndGet(chunk.size.toLong())
                    } catch (_: Exception) {
                        sendFailed.set(true)
                        cancelled.set(true)
                        failed = "客户端断开"
                        break
                    }
                    continue
                }
                if (job.isDone && writes.isEmpty()) break
            }
            // 排空尾包
            while (true) {
                val rest = writes.poll() ?: break
                if (!headerWritten) {
                    sendBegun = System.nanoTime()
                    sentBytes.addAndGet(TtsProtocol.wavHeader(sampleRate).size.toLong())
                    writeWavStart(output, sampleRate)
                    headerWritten = true
                }
                try {
                    output.write(rest)
                    output.flush()
                    sentBytes.addAndGet(rest.size.toLong())
                } catch (_: Exception) {
                    sendFailed.set(true)
                    cancelled.set(true)
                    if (failed == null) failed = "客户端断开"
                    break
                }
            }
            try {
                synth?.get()
            } catch (error: ExecutionException) {
                val cause = error.cause ?: error
                synthError.set(cause)
                throw cause
            }
            if (!headerWritten) {
                writeWavStart(output, sampleRate)
                headerWritten = true
            }
        } catch (error: TtsException) {
            failed = "${error.status} ${error.message}"
            if (!headerWritten) writeText(output, error.status, error.message ?: "failed")
        } catch (_: SynthesisCancelled) {
            failed = "客户端断开"
        } catch (error: Exception) {
            val mapped = httpFailure(error)
            failed = failureLog(error)
            failure = error
            if (!headerWritten) writeText(output, mapped.status, mapped.message)
        } finally {
            cancelled.set(true)
            watched.remove(watch)
            val job = synth
            if (job != null && !job.isDone) {
                try {
                    job.get(2, TimeUnit.SECONDS)
                } catch (_: Exception) {
                }
            }
            var sendInterrupted = sendFailed.get()
            if (headerWritten && (cancelled.get() || stopRequested) && failed == "客户端断开") {
                sendInterrupted = true
            }
            val wallMs = (System.nanoTime() - begun) / 1_000_000.0
            val (segments, spokenMs) = synchronized(statsLock) { count to totalAudioMs }
            if (headerWritten) {
                val sendMs = if (sendBegun == 0L) 0.0 else (System.nanoTime() - sendBegun) / 1_000_000.0
                val sentKB = sentBytes.get() / 1024
                val interrupted = sendInterrupted || sendFailed.get()
                val sendLevel = if (interrupted) LogLevel.WARN else LogLevel.INFO
                val sendNote = if (interrupted) {
                    "音频发送中断 已发 ${segments}段/${sentKB}KB"
                } else {
                    "音频已发完 ${segments}段/${sentKB}KB 用时 ${secondsText(sendMs)} 秒"
                }
                log(sendLevel, LogModule.WEB, "对端=$host $sendNote")
            }
            val ending = failed ?: "完成"
            val level = when (failed) {
                null -> LogLevel.INFO
                "客户端断开" -> LogLevel.WARN
                else -> LogLevel.ERROR
            }
            log(
                level,
                LogModule.WEB,
                "对端=$host $ending ${segments}段 音频 ${secondsText(spokenMs)} 秒 用时 ${secondsText(wallMs)} 秒",
                failure ?: synthError.get(),
            )
            onCall(failed != null && failed != "客户端断开", spokenMs)
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun preview(text: String): String {
        val flat = text.replace("\n", "")
        return if (flat.length <= 24) flat else flat.take(24) + "…"
    }

    private fun readHeaders(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 16 * 1024) {    // 16k
            val value = input.read()
            if (value < 0) break
            out.write(value)
            val bytes = out.toByteArray()
            val n = bytes.size
            if (
                n >= 4 &&
                bytes[n - 4] == '\r'.code.toByte() &&
                bytes[n - 3] == '\n'.code.toByte() &&
                bytes[n - 2] == '\r'.code.toByte() &&
                bytes[n - 1] == '\n'.code.toByte()
            ) {
                break
            }
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun contentLength(lines: List<String>): Int {
        val line = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) } ?: return -1
        return line.substringAfter(":").trim().toIntOrNull() ?: -1
    }

    private fun writeWavStart(output: OutputStream, sampleRate: Int) {
        val head = "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(TtsProtocol.wavHeader(sampleRate))
        output.flush()
    }

    private fun writeText(output: OutputStream, status: Int, message: String) {
        val reason = when (status) {
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val body = message.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private companion object {
        const val MAX_BODY = 1024 * 1024
        const val MAX_CONNECTIONS = 5
        const val WRITE_QUEUE = 8
        const val WRITE_WAIT_MS = 15_000L
        const val WRITE_POLL_MS = 200L
        const val PROBE_TIMEOUT_MS = 1
        const val PROBE_IDLE_MS = 50L
    }
}

internal fun interfaceAddresses(): List<String> {
    val found = LinkedHashSet<String>()
    found.add("127.0.0.1")
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return found.toList()
    for (nif in interfaces) {
        if (!nif.isUp || nif.isLoopback) continue
        for (address in nif.inetAddresses) {
            if (address is Inet4Address && !address.isLoopbackAddress) {
                address.hostAddress?.let { found.add(it) }
            }
        }
    }
    return found.toList()
}
