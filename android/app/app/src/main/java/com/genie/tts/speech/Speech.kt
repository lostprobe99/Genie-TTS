package com.genie.tts.speech

import com.genie.tts.character.CharacterInfo
import com.genie.tts.character.CharacterPackSchema
import com.genie.tts.character.ReferenceLine
import com.genie.tts.R
import com.genie.tts.core.LogLevel
import com.genie.tts.core.LogModule
import com.genie.tts.core.TtsLog
import com.genie.tts.core.shown
import com.genie.tts.service.secondsText
import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import com.genie.tts.speech.g2p.BertAlign
import com.genie.tts.speech.g2p.ChineseFrontend
import com.genie.tts.speech.g2p.EnglishG2p
import com.genie.tts.speech.g2p.G2pFiles
import com.genie.tts.speech.g2p.MixedBert
import com.genie.tts.speech.g2p.MixedSpeech
import com.genie.tts.speech.g2p.SpokenText
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min

internal data class Clip(
    val text: String,
    val samples: FloatArray?,
    val sampleRate: Int,
    val error: ClipIssue?,
)

internal sealed class ClipIssue {
    data object Unread : ClipIssue()
    data class Failed(val error: Throwable) : ClipIssue()
}

internal class RefMismatch : Exception()

internal class Speech(
    private val filesDir: File,
    private val openAsset: (String) -> InputStream,
) : AutoCloseable {
    private var engine: TtsEngine? = null
    private var engineKey: String? = null
    private var prosody: Prosody? = null
    private var frontend: ChineseFrontend? = null
    private var mixed: MixedSpeech? = null
    private var refBert: OwnedTensor? = null
    private var refKey: String? = null
    private var loadedCharacter: LoadedCharacter? = null

    fun prepare(character: CharacterInfo, threads: Int) {
        requireInferenceLane()
        if (Prosody.isReady(filesDir)) referenceBert(character, threads)
        engineFor(character, threads)
        mixed()
    }

    fun synthesize(
        character: CharacterInfo,
        pieces: List<String>,
        speed: Double,
        threads: Int,
        onMark: (loading: Boolean, index: Int) -> Unit = { _, _ -> },
        onPiece: (Int, Clip) -> Unit = { _, _ -> },
        stop: () -> Boolean = { false },
        failFast: Boolean = false,
    ): List<Clip> {
        requireInferenceLane()
        onMark(true, -1)
        mixed()
        val ready = Prosody.isReady(filesDir)
        val ref = if (ready) referenceBert(character, threads) else null
        val loaded = engineFor(character, threads)
        return pieces.mapIndexed { index, piece ->
            if (stop()) throw SynthesisCancelled()
            onMark(false, index)
            val clip = try {
                speakPiece(loaded, character, piece, index, speed, threads, ready, ref, stop)
            } catch (error: SynthesisCancelled) {
                throw error
            } catch (error: Exception) {
                if (failFast) throw error
                Clip(piece, null, characterSampleRate(character), sentenceError(error))
            }
            onPiece(index, clip)
            clip
        }
    }

    private fun speakPiece(
        loaded: TtsEngine,
        character: CharacterInfo,
        piece: String,
        index: Int,
        speed: Double,
        threads: Int,
        ready: Boolean,
        ref: OwnedTensor?,
        stop: () -> Boolean = { false },
    ): Clip {
        val g2pStart = SystemClock.elapsedRealtime()
        val phones = mixed().speak(piece)
        val g2pMs = SystemClock.elapsedRealtime() - g2pStart
        if (phones.ids.isEmpty()) {
            return Clip(piece, null, characterSampleRate(character), ClipIssue.Unread)
        }
        val length = phones.ids.size
        val textSeq = OwnedTensor.fromLongs(
            longArrayOf(1, length.toLong()),
            LongArray(length) { phones.ids[it].toLong() },
        )
        val prosodyStart = SystemClock.elapsedRealtime()
        val bert = textBert(phones, threads, ready)
        val prosodyMs = SystemClock.elapsedRealtime() - prosodyStart
        val report = loaded.synthesize(characterModel(character), textSeq, bert, ::engineLog, ref, speed, stop)
        TtsLog.add(
            LogLevel.INFO,
            LogModule.SPEECH,
            "第 ${index + 1} 句 解码 ${report.decoderSteps}步/${secondsText(report.decoderMs.toDouble())}秒 " +
                "进程CPU ${secondsText(report.decoderCpuMs.toDouble())}秒 " +
                "声码器 ${secondsText(report.vocoderMs.toDouble())}秒 " +
                "进程CPU ${secondsText(report.vocoderCpuMs.toDouble())}秒 语义${report.semanticTokens}token",
        )
        TtsLog.add(
            LogLevel.INFO,
            LogModule.SPEECH,
            sentenceStageLine(
                index + 1,
                g2pMs,
                prosodyMs,
                report.encoderMs,
                report.firstStageMs,
                report.decoderMs,
                report.vocoderMs,
            ),
        )
        if (report.samples.isEmpty()) {
            val spoken = piece.replace("\n", " ").trim()
            TtsLog.add(LogLevel.WARN, LogModule.SPEECH, "解码立即结束，已跳过 第 ${index + 1} 句 $spoken")
            return Clip(piece, null, report.sampleRate, ClipIssue.Unread)
        }
        return Clip(piece, report.samples, report.sampleRate, null)
    }

    fun preview(
        character: CharacterInfo,
        threads: Int,
        onMark: (loading: Boolean, index: Int) -> Unit = { _, _ -> },
        stop: () -> Boolean = { false },
    ): Clip {
        requireInferenceLane()
        val text = ReferenceLine.text(character.root)
        return synthesize(character, listOf(text), 1.0, threads, onMark, stop = stop).single()
    }

    override fun close() {
        requireInferenceLane()
        engine?.close()
        engine = null
        engineKey = null
        loadedCharacter = null
        prosody?.close()
        prosody = null
        refBert = null
        refKey = null
        frontend = null
        mixed = null
    }

    fun dropEngine() {
        requireInferenceLane()
        engine?.close()
        engine = null
        engineKey = null
        refBert = null
        refKey = null
        loadedCharacter = null
    }

    /** 覆盖导入的是当前已加载的角色时，丢掉旧引擎。下一次合成按新文件重新加载。 */
    fun dropIfLoaded(id: String) {
        requireInferenceLane()
        if (loadedCharacterId(engineKey) == id) dropEngine()
    }

    fun dropProsody() {
        requireInferenceLane()
        prosody?.close()
        prosody = null
        refBert = null
        refKey = null
    }

    private fun engineFor(character: CharacterInfo, threads: Int): TtsEngine {
        val key = "${character.id}|$threads"
        if (engine != null && engineKey == key) return engine!!
        dropEngine()
        val created = TtsEngine(OrtEnvironment.getEnvironment(), character.root, threads)
        created.load(::engineLog)
        engine = created
        engineKey = key
        return created
    }

    private fun frontend(): ChineseFrontend {
        frontend?.let { return it }
        val loaded = ChineseFrontend(g2pFiles())
        frontend = loaded
        return loaded
    }

    private fun mixed(): MixedSpeech {
        mixed?.let { return it }
        val files = g2pFiles()
        val loaded = MixedSpeech(
            frontend(),
            EnglishG2p(files) { word, dropped, kept ->
                val phones = dropped.joinToString(" ")
                val message = if (kept == 0) {
                    "英文音素对不上，已跳过 $word，丢掉 $phones"
                } else {
                    "英文音素对不上，已丢掉 $word 里的 $phones，其余继续读"
                }
                TtsLog.add(LogLevel.WARN, LogModule.SPEECH, message)
            },
        )
        mixed = loaded
        return loaded
    }

    /** 朗读资源打不开时给出中文原因，避免主屏只看到「该句合成失败」。 */
    private fun g2pFiles(): G2pFiles = G2pFiles { name ->
        try {
            openAsset("g2p/$name")
        } catch (error: Exception) {
            shown(R.string.g2p_unreadable, "无法读取朗读资源 g2p/$name", error, name)
        }
    }

    private fun prosodySession(threads: Int): Prosody {
        prosody?.let { return it }
        val loaded = Prosody(
            OrtEnvironment.getEnvironment(),
            ProsodyCache.inferenceFile(filesDir),
            threads,
            openAsset("roberta/vocab.txt"),
        )
        prosody = loaded
        return loaded
    }

    private fun textBert(spoken: SpokenText, threads: Int, ready: Boolean): OwnedTensor {
        val values = MixedBert.assemble(spoken, ready) { result ->
            prosodySession(threads).features(result)
        }
        return OwnedTensor.fromFloats(longArrayOf(spoken.ids.size.toLong(), BertAlign.DIM.toLong()), values)
    }

    private fun referenceBert(character: CharacterInfo, threads: Int): OwnedTensor? {
        if (refBert != null && refKey == character.id) return refBert
        refBert = null
        refKey = null
        val spoken = frontend().phones(ReferenceLine.text(character.root))
        val stored = ReferenceLine.storedIds(character.root)
        if (!spoken.ids.contentEquals(stored)) throw RefMismatch()
        val values = prosodySession(threads).features(spoken) ?: throw RefMismatch()
        val tensor = OwnedTensor.fromFloats(longArrayOf(spoken.ids.size.toLong(), 1024), values)
        refBert = tensor
        refKey = character.id
        return tensor
    }

    private fun characterModel(character: CharacterInfo): GenieCase {
        val cached = loadedCharacter
        if (cached != null && cached.id == character.id) return cached.case
        val created = LoadedCharacter(character.id, character.root)
        loadedCharacter = created
        return created.case
    }

    private fun characterSampleRate(character: CharacterInfo): Int {
        val cached = loadedCharacter
        if (cached != null && cached.id == character.id) return cached.case.sampleRate
        return runCatching {
            JSONObject(CharacterPackSchema.manifestFile(character.root).readText())
                .getInt(CharacterPackSchema.KEY_SAMPLE_RATE)
        }.getOrDefault(32000)
    }

    private fun engineLog(level: LogLevel, message: String) {
        TtsLog.add(level, LogModule.SPEECH, message)
    }

    private fun sentenceError(error: Exception): ClipIssue = ClipIssue.Failed(error)
}

/** 同一句各阶段耗时。分隔符只用 ASCII 的 ` | `，方便对照 fp32 和 int8。 */
internal fun sentenceStageLine(
    sentence: Int,
    g2pMs: Long,
    prosodyMs: Long,
    encoderMs: Long,
    firstStageMs: Long,
    decoderMs: Long,
    vocoderMs: Long,
): String = "第 $sentence 句 阶段 | 读音 ${secondsText(g2pMs.toDouble())}秒 | 韵律 ${secondsText(prosodyMs.toDouble())}秒 | " +
    "encoder ${secondsText(encoderMs.toDouble())}秒 | first-stage ${secondsText(firstStageMs.toDouble())}秒 | " +
    "解码 ${secondsText(decoderMs.toDouble())}秒 | 声码器 ${secondsText(vocoderMs.toDouble())}秒"

/** 引擎缓存键是「角色 id|线程数」。没有加载时返回 null。 */
internal fun loadedCharacterId(engineKey: String?): String? {
    val id = engineKey?.substringBefore('|') ?: return null
    return id.takeIf { it.isNotEmpty() }
}

internal fun playSamples(
    context: Context,
    samples: FloatArray,
    sampleRate: Int,
    stop: () -> Boolean,
    onStarted: (focusGranted: Boolean) -> Unit = {},
    onProgress: (played: Int, total: Int) -> Unit = { _, _ -> },
) {
    if (samples.isEmpty()) shown(R.string.play_no_audio, "该句没有有效音频")
    val audioManager = context.getSystemService(AudioManager::class.java)
    val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .build()
    val granted = audioManager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    val minBuffer = AudioTrack.getMinBufferSize(
        sampleRate,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_FLOAT,
    )
    val track = AudioTrack.Builder()
        .setAudioAttributes(attributes)
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setBufferSizeInBytes(max(minBuffer, sampleRate * 4))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    var lastReport = 0L
    fun report(played: Int, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastReport < 200) return
        lastReport = now
        onProgress(played.coerceIn(0, samples.size), samples.size)
    }
    try {
        track.play()
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) shown(R.string.play_failed_start, "播放未能启动")
        onStarted(granted)
        report(0, force = true)
        var offset = 0
        while (offset < samples.size && !stop()) {
            val count = min(4096, samples.size - offset)
            val wrote = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
            if (wrote <= 0) shown(R.string.play_failed_start, "播放未能启动")
            offset += wrote
            report(track.playbackHeadPosition)
        }
        while (!stop() && track.playbackHeadPosition < offset) {
            report(track.playbackHeadPosition)
            Thread.sleep(40)
        }
        if (!stop()) report(offset, force = true)
    } finally {
        audioManager.abandonAudioFocusRequest(focus)
        track.pause()
        track.flush()
        track.release()
    }
}

internal fun speedOf(progress: Int): Double = 0.60 + progress * 0.05

internal fun isQuiet(samples: FloatArray): Boolean {
    if (samples.isEmpty()) return true
    var peak = 0f
    for (sample in samples) {
        val magnitude = kotlin.math.abs(sample)
        if (magnitude > peak) peak = magnitude
    }
    return peak < 0.001f
}

internal fun secondsOf(samples: FloatArray, sampleRate: Int): Double {
    if (sampleRate <= 0) return 0.0
    return samples.size.toDouble() / sampleRate
}
