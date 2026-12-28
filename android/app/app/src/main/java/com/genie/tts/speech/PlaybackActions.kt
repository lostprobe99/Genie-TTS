package com.genie.tts.speech

import com.genie.tts.R
import com.genie.tts.core.StateStore
import com.genie.tts.core.UiStrings
import com.genie.tts.core.uiText
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal enum class PlaybackKind { None, Sentences, Preview }

/** 播放这一刻的状态。句子播放写在 [note]，试听写在 [banner]。 */
internal data class PlaybackState(
    val playing: Boolean = false,
    val kind: PlaybackKind = PlaybackKind.None,
    val previewId: String? = null,
    val active: Int = -1,
    val note: String = "",
    val noteProgress: Boolean = false,
    val notePlayingLine: Boolean = false,
    val noteWarn: Boolean = false,
    val focusGranted: Boolean = true,
    val banner: String? = null,
    val bannerOwned: Boolean = false,
    val alert: String? = null,
    val alertId: Long = 0,
)

/**
 * 句子播放和试听播放。合成队列不在这里。
 * 停掉上一轮之后，那一轮不再改状态。
 */
internal class PlaybackActions(
    private val sink: (
        samples: FloatArray,
        sampleRate: Int,
        stop: () -> Boolean,
        onStarted: (Boolean) -> Unit,
        onProgress: (Int, Int) -> Unit,
    ) -> Unit,
    private val player: AudioPlayer = AudioPlayer(),
    private val store: StateStore<PlaybackState> = StateStore(PlaybackState()),
) {
    private val generation = AtomicInteger(0)

    fun current(): PlaybackState = store.current()

    fun listen(listener: (PlaybackState) -> Unit): () -> Unit = store.listen(listener)

    fun close() {
        generation.incrementAndGet()
        player.stop()
    }

    /** 没在放就不改状态行，也不动横幅。正在放就停掉并清掉这一轮的字。 */
    fun quietStop() {
        val now = store.current()
        val hadAudio = now.playing || now.previewId != null || now.active >= 0
        generation.incrementAndGet()
        player.stop()
        if (!hadAudio) return
        store.update {
            it.copy(
                playing = false,
                kind = PlaybackKind.None,
                previewId = null,
                active = -1,
                note = "",
                noteProgress = false,
                notePlayingLine = false,
                noteWarn = false,
                banner = null,
                bannerOwned = true,
            )
        }
    }

    fun stop() {
        val wasPlaying = store.current().playing
        quietStop()
        if (wasPlaying) showStopped()
    }

    fun showStopped() {
        val stopped = StatusNote(UiStrings.get(R.string.synth_stopped), progress = true)
        store.update {
            it.copy(
                note = stopped.text,
                noteProgress = stopped.progress,
                notePlayingLine = stopped.playingLine,
                noteWarn = stopped.warn,
                playing = false,
                banner = null,
                bannerOwned = true,
            )
        }
    }

    fun hideBanner() {
        store.update { it.copy(banner = null, bannerOwned = true) }
    }

    fun beginPreview(id: String) {
        quietStop()
        store.update {
            it.copy(
                playing = false,
                kind = PlaybackKind.Preview,
                previewId = id,
                active = -1,
                note = "",
                noteProgress = false,
                notePlayingLine = false,
                noteWarn = false,
                banner = UiStrings.get(R.string.loading_model),
                bannerOwned = true,
            )
        }
    }

    fun previewStatus(text: String) {
        store.update { it.copy(banner = text, bannerOwned = true) }
    }

    /** 试听被取消时收起横幅，不弹提示。 */
    fun endPreview() {
        generation.incrementAndGet()
        player.stop()
        store.update {
            it.copy(
                playing = false,
                kind = PlaybackKind.None,
                previewId = null,
                active = -1,
                note = "",
                noteProgress = false,
                notePlayingLine = false,
                noteWarn = false,
                banner = null,
                bannerOwned = true,
            )
        }
    }

    fun failPreview(message: String) {
        generation.incrementAndGet()
        player.stop()
        store.update {
            it.copy(
                playing = false,
                kind = PlaybackKind.None,
                previewId = null,
                active = -1,
                note = "",
                noteProgress = false,
                notePlayingLine = false,
                noteWarn = false,
                banner = null,
                bannerOwned = true,
                alert = message,
                alertId = it.alertId + 1,
            )
        }
    }

    fun play(indexes: List<Int>, clips: List<Clip?>) {
        if (indexes.isEmpty()) return
        quietStop()
        val ticket = generation.incrementAndGet()
        store.update {
            it.copy(
                playing = true,
                kind = PlaybackKind.Sentences,
                previewId = null,
                active = -1,
                note = UiStrings.get(R.string.play_starting),
                noteProgress = true,
                notePlayingLine = false,
                noteWarn = false,
                focusGranted = true,
                banner = null,
                bannerOwned = true,
            )
        }
        player.start(
            block = { stop ->
                val cancelled = { stop() || ticket != generation.get() }
                for (index in indexes) {
                    if (cancelled()) return@start
                    val clip = clips.getOrNull(index) ?: continue
                    val samples = clip.samples ?: continue
                    val quiet = isQuiet(samples)
                    if (ticket != generation.get()) return@start
                    store.update { state ->
                        if (ticket != generation.get()) state else state.copy(active = index)
                    }
                    sink(
                        samples,
                        clip.sampleRate,
                        cancelled,
                        { granted ->
                            if (cancelled()) return@sink
                            store.update { state ->
                                if (ticket != generation.get()) state
                                else state.withNote(
                                    playLine(index, 0, samples.size, clip.sampleRate, quiet, granted),
                                ).copy(focusGranted = granted)
                            }
                        },
                        { played, total ->
                            if (cancelled()) return@sink
                            store.update { state ->
                                if (ticket != generation.get()) state
                                else state.withNote(
                                    playLine(index, played, total, clip.sampleRate, quiet, state.focusGranted),
                                )
                            }
                        },
                    )
                }
            },
            onComplete = {
                if (ticket != generation.get()) return@start
                store.update {
                    it.copy(
                        playing = false,
                        kind = PlaybackKind.None,
                        active = -1,
                        note = UiStrings.get(R.string.play_finished),
                        noteProgress = true,
                        notePlayingLine = false,
                        noteWarn = false,
                        banner = null,
                        bannerOwned = true,
                    )
                }
            },
            onError = { error ->
                if (ticket != generation.get()) return@start
                store.update {
                    it.copy(
                        playing = false,
                        kind = PlaybackKind.None,
                        active = -1,
                        note = uiText(error),
                        noteProgress = false,
                        notePlayingLine = false,
                        noteWarn = false,
                        banner = null,
                        bannerOwned = true,
                    )
                }
            },
        )
    }

    fun playPreview(id: String, samples: FloatArray, sampleRate: Int, quiet: Boolean) {
        val ticket = generation.incrementAndGet()
        store.update {
            it.copy(
                playing = true,
                kind = PlaybackKind.Preview,
                previewId = id,
                active = -1,
                note = "",
                focusGranted = true,
                bannerOwned = true,
                banner = UiStrings.get(if (quiet) R.string.sentence_quiet else R.string.preview_starting),
            )
        }
        player.start(
            block = { stop ->
                val cancelled = { stop() || ticket != generation.get() }
                sink(
                    samples,
                    sampleRate,
                    cancelled,
                    { granted ->
                        if (cancelled()) return@sink
                        store.update { state ->
                            if (ticket != generation.get()) state
                            else state.copy(
                                focusGranted = granted,
                                banner = previewLine(0, samples.size, sampleRate, quiet, granted),
                            )
                        }
                    },
                    { played, total ->
                        if (cancelled()) return@sink
                        store.update { state ->
                            if (ticket != generation.get()) state
                            else state.copy(
                                banner = previewLine(played, total, sampleRate, quiet, state.focusGranted),
                            )
                        }
                    },
                )
            },
            onComplete = {
                if (ticket != generation.get()) return@start
                store.update {
                    it.copy(
                        playing = false,
                        kind = PlaybackKind.None,
                        previewId = null,
                        active = -1,
                        banner = null,
                        bannerOwned = true,
                    )
                }
            },
            onError = { error ->
                if (ticket != generation.get()) return@start
                store.update {
                    it.copy(
                        playing = false,
                        kind = PlaybackKind.None,
                        previewId = null,
                        active = -1,
                        banner = null,
                        bannerOwned = true,
                        alert = uiText(error),
                        alertId = it.alertId + 1,
                    )
                }
            },
        )
    }

    private fun playLine(
        index: Int,
        played: Int,
        total: Int,
        sampleRate: Int,
        quiet: Boolean,
        granted: Boolean,
    ): StatusNote {
        val clock = UiStrings.get(R.string.audio_clock, formatCount(played, sampleRate), formatCount(total, sampleRate))
        val head = UiStrings.get(R.string.play_line, index + 1, clock)
        return when {
            quiet -> StatusNote(
                UiStrings.get(R.string.play_line_quiet, head),
                progress = true,
                playingLine = true,
                warn = true,
            )
            !granted -> StatusNote(
                UiStrings.get(R.string.note_with_busy, UiStrings.get(R.string.audio_busy), head),
                warn = true,
            )
            else -> StatusNote(head, progress = true, playingLine = true)
        }
    }

    private fun previewLine(played: Int, total: Int, sampleRate: Int, quiet: Boolean, granted: Boolean): String {
        val clock = UiStrings.get(R.string.audio_clock, formatCount(played, sampleRate), formatCount(total, sampleRate))
        return when {
            quiet -> UiStrings.get(R.string.preview_line_quiet, clock)
            !granted -> UiStrings.get(R.string.note_with_busy, UiStrings.get(R.string.audio_busy), UiStrings.get(R.string.preview_line, clock))
            else -> UiStrings.get(R.string.preview_line, clock)
        }
    }

    private fun formatCount(samples: Int, sampleRate: Int): String {
        val seconds = if (sampleRate <= 0) 0.0 else samples.toDouble() / sampleRate
        return "%.1f".format(Locale.US, seconds)
    }
}

private fun PlaybackState.withNote(note: StatusNote): PlaybackState = copy(
    note = note.text,
    noteProgress = note.progress,
    notePlayingLine = note.playingLine,
    noteWarn = note.warn,
)

internal fun invalidateSpokenAudio(playback: PlaybackActions, synthesis: SynthesisActions) {
    val hadClips = synthesis.current().clips.isNotEmpty()
    val wasPlaying = playback.current().playing
    playback.quietStop()
    if (!hadClips) {
        if (wasPlaying) playback.showStopped()
        return
    }
    synthesis.clear()
}
