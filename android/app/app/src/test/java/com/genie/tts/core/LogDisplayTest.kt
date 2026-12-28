package com.genie.tts.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogDisplayTest {
    @Test
    fun webRequestSplitsPreviewOntoTheMainLine() {
        val line = LogLine(
            "2026-12-28",
            "10:01:25.910",
            LogLevel.INFO,
            "Web",
            "对端=127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。",
        )
        val shown = presentLogLine(line)
        assertEquals("陆舟猜的确实没错。", shown.primary)
        assertEquals("对端=127.0.0.1 请求 | sanyueqi, split=true, 10字", shown.detail)
        val spaced = presentLogLine(
            line.copy(message = "对端 127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。"),
        )
        assertEquals("陆舟猜的确实没错。", spaced.primary)
        assertEquals("对端 127.0.0.1 请求 | sanyueqi, split=true, 10字", spaced.detail)
        val bare = presentLogLine(
            line.copy(message = "127.0.0.1 请求 | sanyueqi, split=true, 10字 | 陆舟猜的确实没错。"),
        )
        assertEquals("陆舟猜的确实没错。", bare.primary)
        assertEquals("127.0.0.1 请求 | sanyueqi, split=true, 10字", bare.detail)
    }

    @Test
    fun oldLinesWithoutPipeStayOnTheMainLine() {
        val line = LogLine(
            "2026-12-28",
            "10:01:25.910",
            LogLevel.INFO,
            "Web",
            "127.0.0.1 请求 sanyueqi split=true 10字 陆舟猜的确实没错。",
        )
        val shown = presentLogLine(line)
        assertEquals(line.message, shown.primary)
        assertEquals(null, shown.detail)
    }

    @Test
    fun monitorSummaryKeepsTemperaturesAndHidesTheRestUntilExpanded() {
        val message =
            "请求后 | CPU: 整机= 51%, 本进程=230%; 内存: 本进程= 4005MB, 可用= 3234MB, 总量=15238MB; 温度: 电池=36.0°C, 机身=31.4°C, CPU= 68.6°C, 热状态=正常"
        val line = LogLine("2026-12-28", "10:01:28.010", LogLevel.INFO, "性能监控", message)
        val collapsed = presentLogLine(line, expanded = false)
        assertEquals("请求后  电池 36.0°C  CPU 68.6°C  热状态 正常", collapsed.primary)
        assertTrue(collapsed.expandable)
        assertTrue(collapsed.detail!!.contains("整机="))
        assertFalse(collapsed.detail!!.contains("温度:"))
        val expanded = presentLogLine(line, expanded = true)
        assertTrue(expanded.detail!!.contains("温度:"))
        assertFalse(expanded.detail!!.contains("状态:"))
        val boot = presentLogLine(
            LogLine(
                "2026-12-28",
                "10:00:08.502",
                LogLevel.INFO,
                "性能监控",
                "开机   | CPU: 整机=  --, 本进程=  --; 内存: 本进程=  210MB, 可用= 4100MB, 总量=15238MB; 温度: 电池=34.0°C, 机身=31.2°C, CPU= 48.0°C, 热状态=正常; 状态: 进程=前台服务, 电池优化=已忽略, 省电=关, Doze=关, 屏幕=亮, 唤醒锁=未持有",
            ),
            expanded = true,
        )
        assertTrue(boot.detail!!.contains("唤醒锁=未持有"))
        val change = presentLogLine(
            LogLine("2026-12-28", "10:03:00.000", LogLevel.INFO, "性能监控", "状态变化 | 屏幕=灭"),
        )
        assertEquals("状态变化", change.primary)
        assertEquals("屏幕=灭", change.detail)
    }

    @Test
    fun overheatMarksThermalAndCpuOnTheMainLine() {
        val message =
            "请求后 | CPU: 整机= 62%, 本进程=280%; 内存: 本进程= 4008MB, 可用= 3124MB, 总量=15238MB; 温度: 电池=37.0°C, 机身=32.7°C, CPU= 92.3°C, 热状态=轻微"
        val shown = presentLogLine(LogLine("2026-12-28", "10:02:18.260", LogLevel.INFO, "性能监控", message))
        assertTrue(shown.boldParts.contains("热状态 轻微"))
        assertTrue(shown.boldParts.contains("CPU 92.3°C"))
    }

    @Test
    fun sentenceTimingUsesTheSecondaryLineAndKeepsOriginalWording() {
        val line = LogLine(
            "2026-12-28",
            "10:01:27.980",
            LogLevel.INFO,
            "语音合成",
            "第 1 句 解码 70步/1.6秒 进程CPU 1.3秒 声码器 0.3秒 进程CPU 0.2秒 语义98token",
        )
        val shown = presentLogLine(line)
        assertTrue(shown.detailOnly)
        assertEquals(line.message, shown.detail)
    }

}
