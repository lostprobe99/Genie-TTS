package com.genie.tts.core

/** 日志页一行怎么拆。文件原文不动，只决定主行、小字和要不要展开。 */
internal data class LogPresentation(
    val primary: String,
    val detail: String? = null,
    val detailOnly: Boolean = false,
    val expandable: Boolean = false,
    val boldParts: List<String> = emptyList(),
)

internal data class LogGroupMark(
    val group: Int,
    val warn: Boolean,
)

private val SENTENCE_TIMING = Regex("""^第 \d+ 句 解码 """)
private val MONITOR_EVENT = Regex("""^(开机|请求前|请求后|心跳后)\s*\|""")
private val STATE_CHANGE = Regex("""^状态变化\s*\|""")
private val TEMP_FIELD = Regex("""(电池|机身|CPU|热状态)=\s*([^,;]+)""")

internal fun presentLogLine(line: LogLine, expanded: Boolean = false): LogPresentation {
    val message = line.message
    if (line.module == "性能监控" && MONITOR_EVENT.containsMatchIn(message)) {
        return presentMonitor(message, expanded)
    }
    if (line.module == "性能监控" && STATE_CHANGE.containsMatchIn(message)) {
        return LogPresentation(
            primary = "状态变化",
            detail = message.substringAfter(" | ", message).trim(),
        )
    }
    if (line.module == "Web" && " | " in message && " 请求 | " in message) {
        val parts = message.split(" | ")
        if (parts.size >= 3) {
            return LogPresentation(
                primary = parts.last(),
                detail = parts.dropLast(1).joinToString(" | "),
            )
        }
    }
    if (SENTENCE_TIMING.containsMatchIn(message)) {
        return LogPresentation(primary = message, detail = message, detailOnly = true)
    }
    return LogPresentation(primary = message, boldParts = alertParts(message))
}

internal fun assignLogGroups(lines: List<LogLine>): List<LogGroupMark> {
    val marks = ArrayList<LogGroupMark>(lines.size)
    var group = 0
    var open = false
    var warn = false
    val pending = ArrayList<Int>()
    fun flush() {
        pending.forEach { index -> marks[index] = LogGroupMark(group, warn) }
        pending.clear()
    }
    lines.forEachIndexed { index, line ->
        if (startsRequest(line)) {
            if (open) flush()
            group += 1
            open = true
            warn = false
        }
        if (!open) {
            marks.add(LogGroupMark(0, false))
            return@forEachIndexed
        }
        marks.add(LogGroupMark(group, false))
        pending.add(index)
        if (line.level == LogLevel.WARN || line.level == LogLevel.ERROR) warn = true
        if (endsRequest(line)) {
            flush()
            open = false
            warn = false
        }
    }
    if (open) flush()
    return marks
}

private fun presentMonitor(message: String, expanded: Boolean): LogPresentation {
    val event = message.substringBefore(" | ").trim()
    val body = message.substringAfter(" | ", "")
    val temps = TEMP_FIELD.findAll(body).associate { it.groupValues[1] to it.groupValues[2].trim() }
    val battery = temps["电池"] ?: "--"
    val cpu = temps["CPU"] ?: "--"
    val thermal = temps["热状态"]?.trim().orEmpty().ifBlank { "--" }
    val primary = "$event  电池 $battery  CPU $cpu  热状态 $thermal"
    val bold = buildList {
        if (thermal != "正常" && thermal != "--") add("热状态 $thermal")
        val cpuValue = cpu.removeSuffix("°C").trim().toFloatOrNull()
        if (cpuValue != null && cpuValue >= 80f) add("CPU $cpu")
    }
    val detail = if (expanded) body else compactMonitor(body)
    return LogPresentation(
        primary = primary,
        detail = detail,
        expandable = true,
        boldParts = bold,
    )
}

private fun compactMonitor(body: String): String {
    val cpu = body.substringAfter("CPU: ", "").substringBefore(";").trim()
    val memory = body.substringAfter("内存: ", "").substringBefore(";").trim()
    return listOfNotNull(
        cpu.takeIf { it.isNotBlank() }?.let { "CPU $it" },
        memory.takeIf { it.isNotBlank() }?.let { "内存 $it" },
    ).joinToString(" | ")
}

private fun alertParts(message: String): List<String> = buildList {
    if ("解码立即结束，已跳过" in message) add("解码立即结束，已跳过")
    if ("播放会空等" in message) {
        val start = message.indexOf("播放会空等")
        val end = message.indexOf(" 秒", start).let { if (it >= 0) it + 2 else message.length }
        add(message.substring(start, end))
    }
    if ("客户端断开" in message) add("客户端断开")
    if ("音频发送中断" in message) add("音频发送中断")
}

private fun startsRequest(line: LogLine): Boolean =
    (line.module == "Web" && " 请求" in line.message) ||
        (line.module == "语音合成" && line.message.startsWith("主屏开始"))

private fun endsRequest(line: LogLine): Boolean {
    val text = line.message
    return (line.module == "Web" && (text.contains(" 完成 ") || "客户端断开" in text || " 503 " in text || text.endsWith(" 404") || " 404 " in text)) ||
        (line.module == "语音合成" && (text.startsWith("主屏完成") || text.startsWith("主屏合成失败")))
}
