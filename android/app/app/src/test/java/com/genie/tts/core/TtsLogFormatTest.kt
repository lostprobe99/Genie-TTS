package com.genie.tts.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsLogFormatTest {
    @Test
    fun prefixPadsLevelAndModuleToFixedWidth() {
        val line = formatLogLine(
            "2026-12-28",
            "10:01:25.910",
            LogLevel.INFO,
            "Web",
            "127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。",
        )
        assertEquals(
            "2026-12-28 10:01:25.910 INFO  Web      127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。",
            line,
        )
        assertEquals(5, displayWidth("INFO "))
        assertEquals(8, displayWidth(padDisplayEnd("Web", 8)))
        assertEquals(8, displayWidth(padDisplayEnd("服务", 8)))
        assertEquals(8, displayWidth("语音合成"))
        assertEquals(8, displayWidth("性能监控"))
    }

    @Test
    fun parserAcceptsOldSingleSpaceAndNewPaddedLines() {
        val old = parseLogLine("2026-12-28 10:01:25.910 INFO Web 127.0.0.1 请求 sanyueqi split=true 10字 陆舟猜的确实没错。", 1)
        assertEquals("Web", old.module)
        assertEquals("127.0.0.1 请求 sanyueqi split=true 10字 陆舟猜的确实没错。", old.message)
        val padded = parseLogLine(
            "2026-12-28 10:01:25.910 INFO  Web      127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。",
            2,
        )
        assertEquals(LogLevel.INFO, padded.level)
        assertEquals("Web", padded.module)
        assertEquals("127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。", padded.message)
        val peer = parseLogLine(
            "2026-12-28 10:01:25.910 INFO  Web      对端=127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。",
            5,
        )
        assertEquals("Web", peer.module)
        assertEquals("对端=127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。", peer.message)
        val spacedPeer = parseLogLine(
            "2026-12-28 10:01:25.910 INFO  Web      对端 127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。",
            7,
        )
        assertEquals("对端 127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。", spacedPeer.message)
        val change = parseLogLine("2026-12-28 10:03:00.000 INFO  性能监控 状态变化 | 屏幕=灭", 6)
        assertEquals("性能监控", change.module)
        assertEquals("状态变化 | 屏幕=灭", change.message)
        val monitor = parseLogLine(
            "2026-12-28 10:01:28.010 INFO  性能监控 请求后 | CPU: 整机=  51%, 本进程= 230%",
            3,
        )
        assertEquals("性能监控", monitor.module)
        assertTrue(monitor.message.startsWith("请求后 |"))
        val legacy = parseLogLine("10:00:01.000 请求前 CPU 采样中", 4)
        assertEquals("性能监控", legacy.module)
        assertEquals("", legacy.date)
    }
}
