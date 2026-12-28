package com.genie.tts.service

import com.genie.tts.core.CpuSample
import com.genie.tts.core.LogLevel
import com.genie.tts.core.ZoneTemp
import com.genie.tts.core.cpuPercents
import com.genie.tts.core.heartbeatStallMs
import com.genie.tts.core.importanceText
import com.genie.tts.core.MachineState
import com.genie.tts.core.MachineTemps
import com.genie.tts.core.machineLine
import com.genie.tts.core.machineState
import com.genie.tts.core.processCpuPercent
import com.genie.tts.core.stateChangeLine
import com.genie.tts.core.zoneTemps
import com.genie.tts.core.parseCpuTotal
import com.genie.tts.core.parseProcessJiffies
import com.genie.tts.core.parseZoneTemp
import com.genie.tts.core.processClause
import com.genie.tts.core.temperatureClause
import com.genie.tts.core.thermalStatusText
import com.genie.tts.speech.SynthesisCancelled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TtsProtocolTest {
    @Test
    fun parsesWebttsBody() {
        val request = TtsProtocol.parseBody(
            """{"character_name":"Feibi","text":" 你好。 ","split_sentence":true}""",
        )
        assertEquals("feibi", request.characterName)
        assertEquals("你好。", request.text)
        assertTrue(request.splitSentence)
    }

    @Test
    fun splitDefaultsOff() {
        val request = TtsProtocol.parseBody("""{"character_name":"sanyueqi","text":"你好"}""")
        assertFalse(request.splitSentence)
    }

    @Test
    fun emptyTextIs400() {
        val error = runCatching { TtsProtocol.parseBody("""{"character_name":"feibi","text":"  "}""") }
            .exceptionOrNull() as TtsException
        assertEquals(400, error.status)
        assertEquals("Text is required", error.message)
    }

    @Test
    fun wavHeaderMatchesWebtts() {
        val header = TtsProtocol.wavHeader(32000)
        assertEquals(44, header.size)
        val view = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals(-1, view.getInt(4))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals(1.toShort(), view.getShort(20))
        assertEquals(1.toShort(), view.getShort(22))
        assertEquals(32000, view.getInt(24))
        assertEquals(64000, view.getInt(28))
        assertEquals(2.toShort(), view.getShort(32))
        assertEquals(16.toShort(), view.getShort(34))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        assertEquals(-1, view.getInt(40))
    }

    @Test
    fun listenPortAcceptsSavedValue() {
        val dir = kotlin.io.path.createTempDirectory("tts-port").toFile()
        assertEquals(8001, TtsPorts.read(dir))
        TtsPorts.write(dir, 9000)
        assertEquals(9000, TtsPorts.read(dir))
        assertNull(TtsPorts.parse("0"))
        assertNull(TtsPorts.parse("65536"))
        assertEquals(80, TtsPorts.parse(" 80 "))
    }

    @Test
    fun pcmUsesInt16() {
        val pcm = TtsProtocol.pcm16(floatArrayOf(0.5f, -1f))
        val view = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16383.toShort(), view.short)
        assertEquals((-32767).toShort(), view.short)
    }

    @Test
    fun segmentLineShowsPlaybackGap() {
        assertEquals(
            "第 1 段 首段等待 3.6 秒，音频 1.1 秒 你好。",
            segmentLine(1, 3600.0, 1100.0, null, "你好。").text,
        )
        val stalled = segmentLine(2, 2400.0, 1100.0, 1100.0, "第二句")
        assertEquals("第 2 段 合成 2.4 秒，音频 1.1 秒，播放会空等 1.3 秒 第二句", stalled.text)
        assertEquals(LogLevel.WARN, stalled.level)
        val steady = segmentLine(2, 800.0, 1100.0, 2000.0, "下一句")
        assertEquals("第 2 段 合成 0.8 秒，音频 1.1 秒 下一句", steady.text)
        assertEquals(LogLevel.INFO, steady.level)
    }

    @Test
    fun machineStatsCoverCpuMemoryAndTemperature() {
        val stat = "cpu  100 0 50 800 50 0 0 0\ncpu0 100 0 50 800 50 0 0 0\n"
        assertEquals(1000L to 850L, parseCpuTotal(stat))
        val self = "42 (genie tts) R 1 1 1 0 -1 0 0 0 0 0 10 20 0 0\n"
        assertEquals(30L, parseProcessJiffies(self))
        val previous = CpuSample(1000, 850, 30)
        val current = CpuSample(1400, 950, 230)
        assertEquals(75 to 200, cpuPercents(previous, current, 4))
        assertEquals(41.7f, parseZoneTemp("41700")!!, 0.05f)
        assertEquals(36.5f, parseZoneTemp("36.5")!!, 0.05f)
        val temps = temperatureClause(
            36.2f,
            listOf(ZoneTemp("cpu-0-0", 48.0f), ZoneTemp("skin-therm", 38.4f), ZoneTemp("battery", 36.0f)),
        )
        assertEquals("电池 36.2°C 机身 38.4°C CPU温 48.0°C", temps)
        assertEquals("严重", thermalStatusText(3))
        val line = machineLine(
            "请求后",
            75,
            200,
            980,
            1400,
            5600,
            zoneTemps(
                36.2f,
                listOf(ZoneTemp("cpu-0-0", 48.0f), ZoneTemp("skin-therm", 38.4f), ZoneTemp("battery", 36.0f)),
            ),
            "中等",
        )
        assertEquals(
            "请求后 | CPU: 整机= 75%, 本进程=200%; 内存: 本进程=  980MB, 可用= 1400MB, 总量= 5600MB; 温度: 电池=36.2°C, 机身=38.4°C, CPU= 48.0°C, 热状态=中等",
            line,
        )
        assertEquals(185, processCpuPercent(1_000, 2_850, 1_000))
        assertEquals(null, processCpuPercent(1_000, 1_100, 0))
    }

    @Test
    fun processStateAndHeartbeatGapShowUpInTheLog() {
        assertEquals("前台服务", importanceText(125))
        assertEquals("缓存", importanceText(400))
        val process = processClause(
            importance = 125,
            ignoringBatteryOptimizations = false,
            powerSave = true,
            deviceIdle = false,
            interactive = true,
            wakeHeld = true,
        )
        assertEquals("进程 前台服务 电池优化 限制中 省电 开 Doze 关 屏幕 亮 唤醒锁 持有", process)
        val line = machineLine(
            "请求前",
            null,
            null,
            4100,
            1800,
            12000,
            MachineTemps(),
            "轻微",
            machineState(125, false, true, false, true, true),
        )
        assertEquals(
            "请求前 | CPU: 整机=  --, 本进程=  --; 内存: 本进程= 4100MB, 可用= 1800MB, 总量=12000MB; 温度: 电池=  --°C, 机身=  --°C, CPU=   --°C, 热状态=轻微",
            line,
        )
        val boot = machineLine(
            "开机",
            null,
            null,
            4100,
            1800,
            12000,
            MachineTemps(),
            "轻微",
            machineState(125, false, true, false, true, false),
            includeState = true,
        )
        assertEquals(
            "开机   | CPU: 整机=  --, 本进程=  --; 内存: 本进程= 4100MB, 可用= 1800MB, 总量=12000MB; 温度: 电池=  --°C, 机身=  --°C, CPU=   --°C, 热状态=轻微; 状态: 进程=前台服务, 电池优化=限制中, 省电=开, Doze=关, 屏幕=亮, 唤醒锁=未持有",
            boot,
        )
        assertEquals(
            "状态变化 | 屏幕=灭",
            stateChangeLine(
                machineState(125, true, false, false, true, false),
                machineState(125, true, false, false, false, true),
            ),
        )
        assertEquals(
            null,
            stateChangeLine(
                machineState(125, true, false, false, true, false),
                machineState(125, true, false, false, true, true),
            ),
        )
        assertEquals(
            MachineState("前台服务", "限制中", "开", "关", "亮", true),
            machineState(125, false, true, false, true, true),
        )
        assertNull(heartbeatStallMs(1_000, 3_200))
        assertEquals(52_600L, heartbeatStallMs(1_000, 53_600))
    }

    @Test
    fun postStreamsOneWav() {
        val seen = mutableListOf<TtsRequest>()
        val logs = mutableListOf<String>()
        var calls = 0
        var failed = 0
        var spoken = 0.0
        val server = TtsServer(
            port = 0,
            characters = { mapOf("feibi" to 32000) },
            speaker = TtsSpeaker { request, _, emit ->
                seen.add(request)
                emit(request.text, floatArrayOf(0.25f, 0.25f))
                CompletableFuture.completedFuture(Unit)
            },
            log = { _, _, message, _ -> logs.add(message) },
            onCall = { bad, ms ->
                calls += 1
                if (bad) failed += 1
                spoken += ms
            },
        )
        server.start()
        try {
            val response = post(server.localPort(), """{"character_name":"feibi","text":"你好"}""")
            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("Content-Type: audio/wav"))
            val audio = response.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            assertEquals("RIFF", String(audio, 0, 4, Charsets.US_ASCII))
            assertEquals(48, audio.size)
            assertEquals("feibi", seen.single().characterName)
            assertFalse(seen.single().splitSentence)
            assertTrue(logs.any { it.contains("对端 ") && it.contains("请求 | feibi, split=false, 2字 | 你好") })
            assertTrue(logs.any { it.contains("第 1 段") && it.contains("音频") && it.contains("你好") })
            assertTrue(logs.any { it.contains("完成") && it.contains("1段") })
            assertEquals(1, calls)
            assertEquals(0, failed)
            assertEquals(2 * 1000.0 / 32000, spoken, 0.001)
        } finally {
            server.stop()
        }
    }

    @Test
    fun postStreamsWhileProducerStillRunning() {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val server = TtsServer(
            port = 0,
            characters = { mapOf("feibi" to 32000) },
            speaker = TtsSpeaker { request, _, emit ->
                CompletableFuture.supplyAsync {
                    started.countDown()
                    emit(request.text, floatArrayOf(0.5f))
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    null
                }
            },
        )
        server.start()
        try {
            val response = postPartialUntilWav(server.localPort(), """{"character_name":"feibi","text":"你好"}""") {
                assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                // 合成仍挂起时，响应侧已经开始推流
                assertFalse(release.await(50, java.util.concurrent.TimeUnit.MILLISECONDS))
                release.countDown()
            }
            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("Content-Type: audio/wav"))
            assertTrue(response.substringAfter("\r\n\r\n").contains("RIFF") || response.contains("RIFF"))
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun unknownCharacterIs404() {
        var calls = 0
        var failed = 0
        var audio = 0.0
        val server = TtsServer(
            0,
            { emptyMap() },
            TtsSpeaker { _, _, _ -> CompletableFuture.completedFuture(Unit) },
            onCall = { bad, ms ->
                calls += 1
                if (bad) failed += 1
                audio += ms
            },
        )
        server.start()
        try {
            val response = post(server.localPort(), """{"character_name":"mika","text":"你好"}""")
            assertTrue(response.startsWith("HTTP/1.1 404"))
            assertTrue(response.contains("character 'mika' not found"))
            assertEquals(1, calls)
            assertEquals(1, failed)
            assertEquals(0.0, audio, 0.0)
        } finally {
            server.stop()
        }
    }

    @Test
    fun sixthConnectionGetsBusy() {
        val hold = CountDownLatch(1)
        val entered = CountDownLatch(5)
        val server = TtsServer(
            port = 0,
            characters = { mapOf("feibi" to 32000) },
            speaker = TtsSpeaker { request, stop, emit ->
                entered.countDown()
                hold.await(8, TimeUnit.SECONDS)
                if (!stop()) emit(request.text, floatArrayOf(0.1f))
                CompletableFuture.completedFuture(Unit)
            },
        )
        server.start()
        val sockets = mutableListOf<Socket>()
        try {
            repeat(5) {
                sockets.add(openTts(server.localPort(), """{"character_name":"feibi","text":"你好"}"""))
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val busy = post(server.localPort(), """{"character_name":"feibi","text":"你好"}""")
            assertTrue(busy.startsWith("HTTP/1.1 503"))
            assertTrue(busy.contains("Server is busy"))
        } finally {
            hold.countDown()
            sockets.forEach { socket ->
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
            server.stop()
        }
    }

    @Test
    fun clientDisconnectStopsTheSpeaker() {
        val started = CountDownLatch(1)
        val sawStop = AtomicBoolean(false)
        val logs = mutableListOf<String>()
        var calls = 0
        var failed = 0
        val server = TtsServer(
            port = 0,
            characters = { mapOf("feibi" to 32000) },
            speaker = TtsSpeaker { request, stop, emit ->
                CompletableFuture.supplyAsync {
                    started.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!stop() && System.nanoTime() < deadline) {
                        Thread.sleep(20)
                    }
                    sawStop.set(stop())
                    if (stop()) throw SynthesisCancelled()
                    emit(request.text, floatArrayOf(0.2f))
                    null
                }
            },
            log = { _, _, message, _ -> logs.add(message) },
            onCall = { bad, _ ->
                calls += 1
                if (bad) failed += 1
            },
        )
        server.start()
        try {
            val socket = openTts(server.localPort(), """{"character_name":"feibi","text":"你好"}""")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            socket.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!sawStop.get() && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertTrue(sawStop.get())
            val logDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (logs.none { it.contains("客户端断开") } && System.nanoTime() < logDeadline) {
                Thread.sleep(20)
            }
            assertTrue(logs.any { it.contains("客户端断开") })
            assertEquals(1, calls)
            assertEquals(0, failed)
        } finally {
            server.stop()
        }
    }

    @Test
    fun clientDisconnectDuringSendStopsTheSpeaker() {
        val sent = CountDownLatch(1)
        val sawStop = AtomicBoolean(false)
        val logs = mutableListOf<String>()
        val server = TtsServer(
            port = 0,
            characters = { mapOf("feibi" to 32000) },
            speaker = TtsSpeaker { request, stop, emit ->
                CompletableFuture.supplyAsync {
                    emit(request.text, FloatArray(3200) { 0.1f })
                    sent.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!stop() && System.nanoTime() < deadline) {
                        Thread.sleep(20)
                    }
                    sawStop.set(stop())
                    if (stop()) throw SynthesisCancelled()
                    null
                }
            },
            log = { _, _, message, _ -> logs.add(message) },
        )
        server.start()
        try {
            val socket = openTts(server.localPort(), """{"character_name":"feibi","text":"你好"}""")
            assertTrue(sent.await(5, TimeUnit.SECONDS))
            socket.soTimeout = 3_000
            val input = socket.getInputStream()
            val head = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64)
            while (!head.toString(Charsets.ISO_8859_1.name()).contains("RIFF")) {
                val n = input.read(buffer)
                if (n < 0) break
                head.write(buffer, 0, n)
            }
            assertTrue(head.toString(Charsets.ISO_8859_1.name()).contains("RIFF"))
            socket.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!sawStop.get() && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertTrue(sawStop.get())
            val logDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (logs.none { it.contains("客户端断开") } && System.nanoTime() < logDeadline) {
                Thread.sleep(20)
            }
            assertTrue(logs.any { it.contains("客户端断开") })
            assertTrue(logs.any { it.contains("音频发送中断") })
        } finally {
            server.stop()
        }
    }

    private fun openTts(port: Int, json: String): Socket {
        val body = json.toByteArray(Charsets.UTF_8)
        val request = "POST /tts HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        val socket = Socket("127.0.0.1", port)
        val output = socket.getOutputStream()
        output.write(request.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
        return socket
    }

    private fun post(port: Int, json: String): String {
        val body = json.toByteArray(Charsets.UTF_8)
        val request = "POST /tts HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        var last: Exception? = null
        repeat(40) {
            try {
                Socket("127.0.0.1", port).use { socket ->
                    val output = socket.getOutputStream()
                    output.write(request.toByteArray(Charsets.US_ASCII))
                    output.write(body)
                    output.flush()
                    return socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                }
            } catch (error: Exception) {
                last = error
                Thread.sleep(25)
            }
        }
        throw last ?: IllegalStateException("connect failed")
    }

    /** 读到 WAV 头后回调，再读完剩余响应；用于验证生产端未结束时已开始写网。 */
    private fun postPartialUntilWav(port: Int, json: String, afterHeader: () -> Unit): String {
        val body = json.toByteArray(Charsets.UTF_8)
        val request = "POST /tts HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        var last: Exception? = null
        repeat(40) {
            try {
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 8_000
                    val output = socket.getOutputStream()
                    output.write(request.toByteArray(Charsets.US_ASCII))
                    output.write(body)
                    output.flush()
                    val input = socket.getInputStream()
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(256)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        val text = out.toString(Charsets.ISO_8859_1.name())
                        if (text.contains("\r\n\r\n") && text.contains("RIFF")) {
                            afterHeader()
                            out.write(input.readBytes())
                            break
                        }
                    }
                    return out.toString(Charsets.ISO_8859_1.name())
                }
            } catch (error: Exception) {
                last = error
                Thread.sleep(25)
            }
        }
        throw last ?: IllegalStateException("connect failed")
    }
}
