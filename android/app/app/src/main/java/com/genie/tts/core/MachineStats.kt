package com.genie.tts.core

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

internal data class CpuSample(val total: Long, val idle: Long, val process: Long)

internal data class ZoneTemp(val type: String, val celsius: Float)

internal fun parseCpuTotal(stat: String): Pair<Long, Long>? {
    val line = stat.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
    val parts = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
    if (parts.size < 4) return null
    val idle = parts[3] + (parts.getOrNull(4) ?: 0L)
    return parts.sum() to idle
}

internal fun parseProcessJiffies(selfStat: String): Long? {
    val end = selfStat.lastIndexOf(')')
    if (end < 0 || end + 2 >= selfStat.length) return null
    val fields = selfStat.substring(end + 2).trim().split(Regex("\\s+"))
    if (fields.size < 13) return null
    val utime = fields[11].toLongOrNull() ?: return null
    val stime = fields[12].toLongOrNull() ?: return null
    return utime + stime
}

internal fun cpuPercents(previous: CpuSample, current: CpuSample, cores: Int): Pair<Int, Int>? {
    val machine = machineCpuPercent(previous.total to previous.idle, current.total to current.idle) ?: return null
    val total = current.total - previous.total
    val proc = (current.process - previous.process).coerceAtLeast(0L)
    val process = if (cores > 0) {
        (proc * cores * 100.0 / total).roundToInt().coerceAtLeast(0)
    } else {
        (proc * 100.0 / total).roundToInt().coerceAtLeast(0)
    }
    return machine to process
}

internal fun machineCpuPercent(previous: Pair<Long, Long>, current: Pair<Long, Long>): Int? {
    val total = current.first - previous.first
    if (total <= 0L) return null
    val idle = (current.second - previous.second).coerceAtLeast(0L)
    return ((total - idle) * 100.0 / total).roundToInt().coerceIn(0, 100)
}

/** 本进程 CPU。100% 表示占满一个核，不依赖 `/proc/stat`。 */
internal fun processCpuPercent(previousCpuMs: Long, currentCpuMs: Long, elapsedMs: Long): Int? {
    if (elapsedMs <= 0L) return null
    val used = (currentCpuMs - previousCpuMs).coerceAtLeast(0L)
    return (used * 100.0 / elapsedMs).roundToInt().coerceAtLeast(0)
}

internal fun parseZoneTemp(text: String): Float? {
    val raw = text.trim().toFloatOrNull() ?: return null
    val celsius = if (kotlin.math.abs(raw) > 200f) raw / 1000f else raw
    if (celsius < -40f || celsius > 150f) return null
    return celsius
}

internal fun temperatureClause(battery: Float?, zones: List<ZoneTemp>): String {
    val parts = ArrayList<String>()
    if (battery != null) parts.add("电池 ${celsiusText(battery)}°C")
    val skin = zones.filter { zone ->
        val type = zone.type.lowercase(Locale.US)
        type.contains("skin") || type.contains("quiet") || type.contains("board")
    }.maxByOrNull { it.celsius }
    val cpu = zones.filter { zone ->
        val type = zone.type.lowercase(Locale.US)
        type.contains("cpu") || type.contains("soc")
    }.maxByOrNull { it.celsius }
    if (skin != null) parts.add("机身 ${celsiusText(skin.celsius)}°C")
    if (cpu != null) parts.add("CPU温 ${celsiusText(cpu.celsius)}°C")
    if (skin == null && cpu == null) {
        val hottest = zones.maxByOrNull { it.celsius }
        if (hottest != null) parts.add("最高 ${celsiusText(hottest.celsius)}°C ${hottest.type}")
    }
    return parts.joinToString(" ")
}

internal fun thermalStatusText(status: Int): String = when (status) {
    0 -> "正常"
    1 -> "轻微"
    2 -> "中等"
    3 -> "严重"
    4 -> "临界"
    5 -> "紧急"
    6 -> "关机"
    else -> status.toString()
}

internal const val HEARTBEAT_INTERVAL_MS = 2_000L
internal const val HEARTBEAT_STALL_MS = 6_000L

/** 心跳两次醒来之间的间隔。明显长于周期时返回这次空档，否则返回 null。 */
internal fun heartbeatStallMs(previous: Long, now: Long, stallMs: Long = HEARTBEAT_STALL_MS): Long? {
    val gap = now - previous
    return if (gap >= stallMs) gap else null
}

internal fun importanceText(importance: Int): String = when (importance) {
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "前台"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "前台服务"
    150 -> "前台休眠"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "可见"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "可感知"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "服务"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING -> "休眠"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_CANT_SAVE_STATE -> "不能保存"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED, 500 -> "缓存"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "已结束"
    else -> importance.toString()
}

internal fun processClause(
    importance: Int?,
    ignoringBatteryOptimizations: Boolean?,
    powerSave: Boolean?,
    deviceIdle: Boolean?,
    interactive: Boolean?,
    wakeHeld: Boolean,
): String {
    val parts = ArrayList<String>(6)
    if (importance != null) parts.add("进程 ${importanceText(importance)}")
    if (ignoringBatteryOptimizations != null) {
        parts.add(if (ignoringBatteryOptimizations) "电池优化 已忽略" else "电池优化 限制中")
    }
    if (powerSave != null) parts.add(if (powerSave) "省电 开" else "省电 关")
    if (deviceIdle != null) parts.add(if (deviceIdle) "Doze 开" else "Doze 关")
    if (interactive != null) parts.add(if (interactive) "屏幕 亮" else "屏幕 灭")
    parts.add(if (wakeHeld) "唤醒锁 持有" else "唤醒锁 未持有")
    return parts.joinToString(" ")
}

internal data class MachineTemps(
    val battery: Float? = null,
    val skin: Float? = null,
    val cpu: Float? = null,
)

internal data class MachineState(
    val process: String? = null,
    val batteryOpt: String? = null,
    val powerSave: String? = null,
    val doze: String? = null,
    val screen: String? = null,
    val wakeHeld: Boolean? = null,
)

internal const val MONITOR_EVENT_WIDTH = 6

internal fun machineLine(
    label: String,
    machineCpu: Int?,
    processCpu: Int?,
    processMb: Int,
    availMb: Int,
    totalMb: Int,
    temps: MachineTemps,
    thermal: String?,
    state: MachineState = MachineState(),
    includeState: Boolean = false,
): String {
    val cpu = "CPU: 整机=${cpuPercent(machineCpu)}, 本进程=${cpuPercent(processCpu)}"
    val memory = "内存: 本进程=${memoryMb(processMb)}, 可用=${memoryMb(availMb)}, 总量=${memoryMb(totalMb)}"
    val heat = "温度: 电池=${tempField(temps.battery, 6)}, 机身=${tempField(temps.skin, 6)}, " +
        "CPU=${tempField(temps.cpu, 7)}, 热状态=${thermalField(thermal)}"
    val body = "$cpu; $memory; $heat"
    val status = if (!includeState) {
        ""
    } else {
        "; 状态: 进程=${stateField(state.process)}, 电池优化=${stateField(state.batteryOpt)}, " +
            "省电=${stateField(state.powerSave)}, Doze=${stateField(state.doze)}, " +
            "屏幕=${stateField(state.screen)}, 唤醒锁=${wakeField(state.wakeHeld)}"
    }
    return "${padDisplayEnd(label, MONITOR_EVENT_WIDTH)} | $body$status"
}

internal fun stateChangeLine(previous: MachineState, current: MachineState): String? {
    val parts = ArrayList<String>(5)
    fun change(name: String, before: String?, after: String?) {
        if (before != after) parts.add("$name=${stateField(after)}")
    }
    change("进程", previous.process, current.process)
    change("电池优化", previous.batteryOpt, current.batteryOpt)
    change("省电", previous.powerSave, current.powerSave)
    change("Doze", previous.doze, current.doze)
    change("屏幕", previous.screen, current.screen)
    if (parts.isEmpty()) return null
    return "状态变化 | ${parts.joinToString(", ")}"
}

internal fun zoneTemps(battery: Float?, zones: List<ZoneTemp>): MachineTemps {
    val skin = zones.filter { zone ->
        val type = zone.type.lowercase(Locale.US)
        type.contains("skin") || type.contains("quiet") || type.contains("board")
    }.maxByOrNull { it.celsius }
    val cpu = zones.filter { zone ->
        val type = zone.type.lowercase(Locale.US)
        type.contains("cpu") || type.contains("soc")
    }.maxByOrNull { it.celsius }
    return MachineTemps(battery, skin?.celsius, cpu?.celsius)
}

internal fun machineState(
    importance: Int?,
    ignoringBatteryOptimizations: Boolean?,
    powerSave: Boolean?,
    deviceIdle: Boolean?,
    interactive: Boolean?,
    wakeHeld: Boolean,
): MachineState = MachineState(
    process = importance?.let(::importanceText),
    batteryOpt = ignoringBatteryOptimizations?.let { if (it) "已忽略" else "限制中" },
    powerSave = powerSave?.let { if (it) "开" else "关" },
    doze = deviceIdle?.let { if (it) "开" else "关" },
    screen = interactive?.let { if (it) "亮" else "灭" },
    wakeHeld = wakeHeld,
)

private fun cpuPercent(value: Int?): String =
    if (value == null) "  --" else "${value}%".padStart(4)

private fun memoryMb(value: Int): String = "${value}MB".padStart(7)

private fun tempField(value: Float?, width: Int): String {
    val text = if (value == null) "--°C" else "${celsiusText(value)}°C"
    return text.padStart(width)
}

private fun thermalField(value: String?): String = padDisplayEnd(value?.takeIf { it.isNotBlank() } ?: "--", 4)

private fun stateField(value: String?): String = value?.takeIf { it.isNotBlank() } ?: "--"

private fun wakeField(held: Boolean?): String = when (held) {
    true -> "持有"
    false -> "未持有"
    null -> "--"
}

private fun celsiusText(value: Float): String = "%.1f".format(Locale.US, value)

internal class MachineProbe(private val context: Context) {
    private var lastMachine: Pair<Long, Long>? = null
    private var lastProcessCpuMs: Long? = null
    private var lastProcessAt: Long? = null
    private var lastState: MachineState? = null

    @Synchronized
    fun snapshot(label: String, wakeHeld: Boolean = false, includeState: Boolean = false): String {
        val machineNow = readMachineCpu()
        val machinePct = if (machineNow != null && lastMachine != null) {
            machineCpuPercent(lastMachine!!, machineNow)
        } else {
            null
        }
        if (machineNow != null) lastMachine = machineNow
        val processPct = readProcessCpuPercent()
        val memory = readMemory()
        return machineLine(
            label,
            machinePct,
            processPct,
            memory.processMb,
            memory.availMb,
            memory.totalMb,
            zoneTemps(readBattery(), readZones()),
            readThermalStatus(),
            readProcess(wakeHeld),
            includeState,
        )
    }

    /** 与上次快照比较。唤醒锁变化忽略。第一次只记下，不报变化。 */
    @Synchronized
    fun pollStateChange(wakeHeld: Boolean = false): String? {
        val current = readProcess(wakeHeld)
        val previous = lastState
        lastState = current
        if (previous == null) return null
        return stateChangeLine(previous, current)
    }

    private fun readProcess(wakeHeld: Boolean): MachineState {
        val importance = runCatching {
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            state.importance
        }.getOrNull()
        val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val ignoring = power?.let {
            runCatching { it.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
        }
        val powerSave = power?.let { runCatching { it.isPowerSaveMode }.getOrNull() }
        val idle = power?.let { runCatching { it.isDeviceIdleMode }.getOrNull() }
        val interactive = power?.let { runCatching { it.isInteractive }.getOrNull() }
        return machineState(importance, ignoring, powerSave, idle, interactive, wakeHeld)
    }

    private fun readMachineCpu(): Pair<Long, Long>? {
        val stat = readText(File("/proc/stat")) ?: return null
        return parseCpuTotal(stat)
    }

    private fun readProcessCpuPercent(): Int? {
        val cpuMs = android.os.Process.getElapsedCpuTime()
        val now = android.os.SystemClock.elapsedRealtime()
        val previousCpu = lastProcessCpuMs
        val previousAt = lastProcessAt
        lastProcessCpuMs = cpuMs
        lastProcessAt = now
        if (previousCpu == null || previousAt == null) return null
        return processCpuPercent(previousCpu, cpuMs, now - previousAt)
    }

    private fun readMemory(): MemoryMb {
        val manager = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val pssKb = runCatching {
            manager.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid())).firstOrNull()?.totalPss ?: 0
        }.getOrDefault(0)
        return MemoryMb(
            processMb = (pssKb / 1024).coerceAtLeast(0),
            availMb = (info.availMem / (1024 * 1024)).toInt().coerceAtLeast(0),
            totalMb = (info.totalMem / (1024 * 1024)).toInt().coerceAtLeast(0),
        )
    }

    private fun readBattery(): Float? {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return null
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE) return null
        return tenths / 10f
    }

    private fun readZones(): List<ZoneTemp> {
        val dirs = File("/sys/class/thermal").listFiles() ?: return emptyList()
        return dirs.mapNotNull { dir ->
            if (!dir.isDirectory || !dir.name.startsWith("thermal_zone")) return@mapNotNull null
            val type = readText(File(dir, "type"))?.trim().orEmpty()
            val temp = readText(File(dir, "temp"))?.let(::parseZoneTemp) ?: return@mapNotNull null
            if (type.isEmpty()) return@mapNotNull null
            ZoneTemp(type, temp)
        }
    }

    private fun readThermalStatus(): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        val status = runCatching {
            context.getSystemService(PowerManager::class.java).currentThermalStatus
        }.getOrNull() ?: return null
        return thermalStatusText(status)
    }

    private fun readText(file: File): String? {
        return runCatching { if (file.isFile) file.readText() else null }.getOrNull()
    }

    private data class MemoryMb(val processMb: Int, val availMb: Int, val totalMb: Int)
}
