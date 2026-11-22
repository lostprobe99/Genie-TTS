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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal fun interface TtsSpeaker {
    fun speak(request: TtsRequest, stop: () -> Boolean, emit: (String, FloatArray) -> Unit)
}

internal fun interface ServerLog {
    fun write(level: LogLevel, module: LogModule, message: String, error: Throwable?)
}

private operator fun ServerLog.invoke(level: LogLevel, module: LogModule, message: String, error: Throwable? = null) =
    write(level, module, message, error)

internal class TtsServer(
    private val port: Int,
    private val characters: () -> Map<String, Int>,
    private val speaker: TtsSpeaker,
    private val log: ServerLog = ServerLog { _, _, _, _ -> },
    private val onCall: (Boolean, Double) -> Unit = { _, _ -> },
) {
    private var socket: ServerSocket? = null
    private var loop: Thread? = null

    @Volatile
    private var stopRequested = false

    // 并发连接上限：超出直接回 503，防线程爆炸
    private val slots = Semaphore(MAX_CONNECTIONS)

    // 在跑的连接，stop 时逐个关闭以解除写阻塞
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    fun start() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        socket = server
        stopRequested = false
        loop = thread(name = "genie-http", isDaemon = true) { acceptLoop(server) }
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
        loop?.join(5000)
        loop = null
        socket = null
        clients.clear()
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

    private fun reject(client: Socket) {
        val host = client.inetAddress?.hostAddress ?: "?"
        log(LogLevel.WARN, LogModule.WEB, "$host 503 服务忙 拒绝")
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
            log(LogLevel.ERROR, LogModule.WEB, "$host ${method.ifBlank { "请求" }} $path 405")
            writeText(output, 405, "Method Not Allowed")
            return
        }
        if (path != "/tts") {
            log(LogLevel.ERROR, LogModule.WEB, "$host $method $path 404")
            writeText(output, 404, "Not Found")
            return
        }
        val length = contentLength(lines)
        if (length !in 0..MAX_BODY) {
            log(LogLevel.ERROR, LogModule.WEB, "$host 正文长度不对")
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
            log(LogLevel.ERROR, LogModule.WEB, "$host ${error.status} ${error.message}")
            writeText(output, error.status, error.message ?: "Text is required")
            onCall(true, 0.0)
            return
        }
        val sampleRate = characters()[request.characterName]
        if (sampleRate == null) {
            log(LogLevel.ERROR, LogModule.WEB, "$host 404 character '${request.characterName}' not found")
            writeText(output, 404, "character '${request.characterName}' not found")
            onCall(true, 0.0)
            return
        }
        val begun = System.nanoTime()
        log(
            LogLevel.INFO,
            LogModule.WEB,
            "$host 请求 ${request.characterName} split=${request.splitSentence} " +
                "${request.text.length}字 ${preview(request.text)}",
        )
        client.soTimeout = 0
        val cancelled = AtomicBoolean(false)
        val watch = thread(name = "genie-http-watch", isDaemon = true) {
            try {
                if (input.read() < 0) cancelled.set(true)
            } catch (_: Exception) {
                cancelled.set(true)
            }
        }
        // 音频经有界队列交给独立写线程：写线程被卡住（客户端不再读流）时
        // offer 超时即判定断开，不再无限阻塞合成线程
        val writes = ArrayBlockingQueue<ByteArray>(WRITE_QUEUE)
        val finished = AtomicBoolean(false)
        val sentBytes = AtomicLong(0)
        val sendFailed = AtomicBoolean(false)
        var sendBegun = 0L
        var writer: Thread? = null
        var started = false
        var count = 0
        var previousAudioMs: Double? = null
        var totalAudioMs = 0.0
        var mark = begun
        var failed: String? = null
        var failure: Throwable? = null
        try {
            speaker.speak(request, { cancelled.get() || stopRequested }) { sentence, samples ->
                val now = System.nanoTime()
                val synthMs = (now - mark) / 1_000_000.0
                mark = now
                if (cancelled.get() || stopRequested) throw SynthesisCancelled()
                if (!started) {
                    started = true
                    sendBegun = System.nanoTime()
                    writer = thread(name = "genie-http-write", isDaemon = true) {
                        try {
                            sentBytes.addAndGet(TtsProtocol.wavHeader(sampleRate).size.toLong())
                            writeWavStart(output, sampleRate)
                            while (true) {
                                val chunk = writes.poll(1, TimeUnit.SECONDS)
                                    ?: if (finished.get()) break else continue
                                output.write(chunk)
                                output.flush()
                                sentBytes.addAndGet(chunk.size.toLong())
                            }
                        } catch (_: Exception) {
                            sendFailed.set(true)
                            cancelled.set(true)
                        }
                    }
                }
                val audioMs = if (sampleRate <= 0) 0.0 else samples.size * 1000.0 / sampleRate
                count += 1
                totalAudioMs += audioMs
                val note = segmentLine(count, synthMs, audioMs, previousAudioMs, sentence)
                log(note.level, LogModule.SPEECH, note.text)
                previousAudioMs = audioMs
                if (!writes.offer(TtsProtocol.pcm16(samples), WRITE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    throw SynthesisCancelled()
                }
            }
            if (started) {
                finished.set(true)
            } else {
                writeWavStart(output, sampleRate)
            }
        } catch (error: TtsException) {
            failed = "${error.status} ${error.message}"
            if (!started) writeText(output, error.status, error.message ?: "failed")
        } catch (_: SynthesisCancelled) {
            failed = "客户端断开"
        } catch (error: Exception) {
            val mapped = httpFailure(error)
            failed = failureLog(error)
            failure = error
            if (!started) writeText(output, mapped.status, mapped.message)
        } finally {
            // 先等写线程把队列里的音频全部发完（最多 10 秒），再记日志、关连接
            finished.set(true)
            writer?.join(10_000)
            var sendInterrupted = false
            if (writer?.isAlive == true) {
                // 写线程卡在 socket 上（客户端不再读流），关连接解除阻塞
                sendInterrupted = true
                try {
                    client.close()
                } catch (_: Exception) {
                }
                writer.join(1000)
            }
            watch.join(1000)
            val wallMs = (System.nanoTime() - begun) / 1_000_000.0
            if (started) {
                val sendMs = (System.nanoTime() - sendBegun) / 1_000_000.0
                val sentKB = sentBytes.get() / 1024
                val interrupted = sendInterrupted || sendFailed.get()
                val sendLevel = if (interrupted) LogLevel.WARN else LogLevel.INFO
                val sendNote = if (interrupted) {
                    "音频发送中断 已发 ${count}段/${sentKB}KB"
                } else {
                    "音频已发完 ${count}段/${sentKB}KB 用时 ${secondsText(sendMs)} 秒"
                }
                log(sendLevel, LogModule.WEB, "$host $sendNote")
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
                "$host $ending ${count}段 音频 ${secondsText(totalAudioMs)} 秒 用时 ${secondsText(wallMs)} 秒",
                failure,
            )
            onCall(failed != null && failed != "客户端断开", totalAudioMs)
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
        const val MAX_CONNECTIONS = 8
        const val WRITE_QUEUE = 8
        const val WRITE_WAIT_MS = 15_000L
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
