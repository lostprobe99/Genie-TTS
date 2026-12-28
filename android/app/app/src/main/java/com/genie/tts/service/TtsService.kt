package com.genie.tts.service

import com.genie.tts.R
import com.genie.tts.character.CharacterRepository
import com.genie.tts.core.HEARTBEAT_INTERVAL_MS
import com.genie.tts.core.UiStrings
import com.genie.tts.core.LogLevel
import com.genie.tts.core.LogModule
import com.genie.tts.core.MachineProbe
import com.genie.tts.core.TtsLog
import com.genie.tts.core.heartbeatStallMs
import com.genie.tts.speech.CancelHandle
import com.genie.tts.speech.Engines
import com.genie.tts.speech.QueueTimeoutException
import com.genie.tts.speech.TextSplitter
import com.genie.tts.speech.inferenceThreads
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class TtsService : Service() {
    private val machine by lazy { MachineProbe(this) }
    private val gate = Any()
    private val wakeHeld = AtomicBoolean(false)
    private var server: TtsServer? = null
    private var stopping = false
    private var generation = 0
    private var listeningPort = 0
    private var heartbeat: Thread? = null
    @Volatile private var heartbeatRunning = false

    override fun onCreate() {
        super.onCreate()
        UiStrings.install(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ServiceNotification.ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val port = TtsPorts.read(filesDir)
        val states = ServiceStates.store
        states.update { it.copy(port = port) }
        CharacterRepository.shared.attach(filesDir)
        TtsLog.attach(filesDir)
        val same = synchronized(gate) {
            states.current().running && server != null && listeningPort == port && !stopping
        }
        if (same) {
            states.update { it.copy(switching = false) }
            return START_STICKY
        }
        stopping = false
        enterForeground(notification())
        rebind(port)
        return START_STICKY
    }

    override fun onDestroy() {
        val current = synchronized(gate) {
            if (stopping) return
            stopping = true
            generation += 1
            val open = server
            server = null
            listeningPort = 0
            open
        }
        val states = ServiceStates.store
        states.update { it.copy(running = false, switching = false, startedAt = 0L) }
        TtsLog.add(LogLevel.INFO, LogModule.SERVICE, "接口已关闭")
        stopHeartbeat()
        thread(name = "genie-http-stop", isDaemon = true) {
            current?.stop()
            states.update { it.copy(requests = 0, failures = 0, audioMs = 0.0) }
            Engines.closeIfIdle { states.current().running }
        }
        super.onDestroy()
    }

    private fun rebind(port: Int) {
        stopHeartbeat()
        val (ticket, previous) = synchronized(gate) {
            generation += 1
            val open = server
            server = null
            listeningPort = 0
            generation to open
        }
        thread(name = "genie-http-bind", isDaemon = true) {
            previous?.stop()
            if (stale(ticket)) return@thread
            try {
                val created = TtsServer(
                    port,
                    ::roster,
                    TtsSpeaker(::speak),
                    log = { level, module, message, error -> TtsLog.add(level, module, message, error) },
                    onCall = { failed, spokenMs ->
                        ServiceStates.store.update { state ->
                            state.copy(
                                requests = state.requests + 1,
                                failures = state.failures + if (failed) 1 else 0,
                                audioMs = state.audioMs + spokenMs,
                            )
                        }
                    },
                )
                created.start()
                val keep = synchronized(gate) {
                    if (ticket != generation || stopping) {
                        false
                    } else {
                        server = created
                        listeningPort = port
                        true
                    }
                }
                if (!keep) {
                    created.stop()
                    return@thread
                }
                val openedAt = SystemClock.elapsedRealtime()
                ServiceStates.store.update { state ->
                    val fresh = state.startedAt == 0L
                    state.copy(
                        port = port,
                        running = true,
                        switching = false,
                        error = null,
                        startedAt = if (fresh) openedAt else state.startedAt,
                        requests = if (fresh) 0 else state.requests,
                        failures = if (fresh) 0 else state.failures,
                        audioMs = if (fresh) 0.0 else state.audioMs,
                    )
                }
                TtsLog.add(LogLevel.INFO, LogModule.SERVICE, "接口已打开 端口 $port")
                logMachine("开机", includeState = true)
                noteStateChange()
                startHeartbeat()
                getSystemService(NotificationManager::class.java).notify(ServiceNotification.ID, notification())
            } catch (error: Exception) {
                if (stale(ticket)) return@thread
                val occupied = error is java.net.BindException
                val uiMessage = if (occupied) {
                    UiStrings.get(R.string.port_occupied, port)
                } else {
                    UiStrings.get(R.string.service_start_failed)
                }
                val logMessage = if (occupied) "端口 $port 已被占用" else "接口没有打开"
                ServiceStates.store.update {
                    it.copy(
                        running = false,
                        switching = false,
                        startedAt = 0L,
                        requests = 0,
                        failures = 0,
                        audioMs = 0.0,
                        error = uiMessage,
                    )
                }
                TtsLog.add(LogLevel.ERROR, LogModule.SERVICE, logMessage, error.takeUnless { occupied })
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun logMachine(label: String, includeState: Boolean = false) {
        val read = runCatching { machine.snapshot(label, wakeHeld.get(), includeState) }
        val line = read.getOrElse { "$label 机器读不到" }
        val level = if (read.isSuccess) LogLevel.INFO else LogLevel.WARN
        TtsLog.add(level, LogModule.MONITOR, line)
        if (!includeState) noteStateChange()
    }

    private fun noteStateChange() {
        val line = runCatching { machine.pollStateChange(wakeHeld.get()) }.getOrNull() ?: return
        TtsLog.add(LogLevel.INFO, LogModule.MONITOR, line)
    }

    private fun startHeartbeat() {
        synchronized(gate) {
            if (stopping || server == null) return
            stopHeartbeatLocked()
            heartbeatRunning = true
            heartbeat = thread(name = "genie-heartbeat", isDaemon = true) {
                watchHeartbeat()
            }
        }
    }

    private fun watchHeartbeat() {
        var last = SystemClock.elapsedRealtime()
        while (heartbeatRunning) {
            try {
                Thread.sleep(HEARTBEAT_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!heartbeatRunning) break
            val now = SystemClock.elapsedRealtime()
            val stall = heartbeatStallMs(last, now)
            last = now
            noteStateChange()
            if (stall != null) {
                TtsLog.add(LogLevel.WARN, LogModule.MONITOR, "心跳中断 ${secondsText(stall.toDouble())} 秒")
                logMachine("心跳后")
            }
        }
    }

    private fun stopHeartbeat() {
        synchronized(gate) { stopHeartbeatLocked() }
    }

    private fun stopHeartbeatLocked() {
        heartbeatRunning = false
        heartbeat?.interrupt()
        heartbeat = null
    }

    private fun stale(ticket: Int): Boolean {
        return synchronized(gate) { ticket != generation || stopping }
    }

    private fun roster(): Map<String, Int> {
        return CharacterRepository.shared.all().associate { it.id to it.sampleRate.coerceAtLeast(1) }
    }

    /**
     * 对齐 web `tts_async`：等到轮到推理车道后返回 Future，emit 在 infer 上回调；
     * HTTP conn 侧负责写 socket，不再阻塞整段合成。
     */
    private fun speak(
        request: TtsRequest,
        stop: () -> Boolean,
        emit: (String, FloatArray) -> Unit,
    ): java.util.concurrent.Future<*> {
        val character = CharacterRepository.shared.find(request.characterName)
            ?: throw TtsException(404, "character '${request.characterName}' not found")
        val pieces = if (request.splitSentence) {
            TextSplitter().split(request.text)
        } else {
            listOf(request.text)
        }
        if (pieces.isEmpty()) throw TtsException(400, "Text is required")
        val speech = Engines.get(filesDir) { assets.open(it) }
        val threads = inferenceThreads()
        val power = getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "genie:tts")
        lock.setReferenceCounted(false)
        val handle = CancelHandle(stop)
        try {
            return Engines.scheduler.submit(QUEUE_WAIT_MS, handle) { stopNow ->
                lock.acquire(15 * 60 * 1000L)
                wakeHeld.set(true)
                logMachine("请求前")
                try {
                    val prepareStarted = System.nanoTime()
                    try {
                        speech.prepare(character, threads)
                    } catch (error: Exception) {
                        throw TtsException(503, "failed to load character '${request.characterName}': ${error.message}")
                    }
                    val prepareMs = (System.nanoTime() - prepareStarted) / 1_000_000.0
                    TtsLog.add(
                        LogLevel.INFO,
                        LogModule.SPEECH,
                        "模型就绪 ${secondsText(prepareMs)} 秒 ${request.characterName} ${pieces.size}句 ${threads}线程",
                    )
                    speech.synthesize(
                        character,
                        pieces,
                        speed = 1.0,
                        threads = threads,
                        onPiece = { _, clip ->
                            val samples = clip.samples ?: return@synthesize
                            emit(clip.text, samples)
                        },
                        stop = stopNow,
                        failFast = true,
                    )
                } finally {
                    logMachine("请求后")
                    wakeHeld.set(false)
                    if (lock.isHeld) lock.release()
                }
            }
        } catch (error: QueueTimeoutException) {
            handle.cancel()
            throw TtsException(503, "合成排队超时")
        }
    }

    private fun notification() = ServiceNotification.build(this, ServiceStates.store.current().port)

    private fun enterForeground(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ServiceNotification.ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ServiceNotification.ID, notification)
        }
    }

    companion object {
        const val EXTRA_PAGE = "page"
        const val PAGE_SERVICE = "service"
        const val QUEUE_WAIT_MS = 60_000L
    }
}
