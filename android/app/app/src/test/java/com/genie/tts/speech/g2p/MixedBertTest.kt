package com.genie.tts.speech.g2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MixedBertTest {
    @Test
    fun idsMatchSegmentPhoneCounts() {
        val spoken = mixedSpeak("我喜欢Apple。")
        assertEquals(spoken.ids.size, MixedBert.phoneCount(spoken))
        val chinese = spoken.segments.filterIsInstance<SpeechSegment.Chinese>()
        val english = spoken.segments.filterIsInstance<SpeechSegment.English>()
        assertTrue(chinese.isNotEmpty())
        assertEquals(1, english.size)
        assertEquals(
            spoken.ids.size,
            chinese.sumOf { it.result.ids.size } + english.sumOf { it.count },
        )
    }

    @Test
    fun unreadProsodyLeavesAllZeros() {
        val spoken = mixedSpeak("我喜欢Apple。")
        val bert = MixedBert.assemble(spoken, ready = false) { error("韵律未就绪时不应取中文特征") }
        assertEquals(spoken.ids.size * BertAlign.DIM, bert.size)
        assertTrue(bert.all { it == 0f })
    }

    @Test
    fun chineseRowsTakeProsodyAndEnglishRowsStayZero() {
        val spoken = mixedSpeak("我喜欢Apple。")
        val bert = MixedBert.assemble(spoken, ready = true) { result ->
            FloatArray(result.ids.size * BertAlign.DIM) { 1f }
        }
        assertEquals(spoken.ids.size * BertAlign.DIM, bert.size)
        var offset = 0
        for (segment in spoken.segments) {
            when (segment) {
                is SpeechSegment.Chinese -> {
                    val count = segment.result.ids.size
                    for (row in 0 until count) {
                        val start = (offset + row) * BertAlign.DIM
                        assertEquals(1f, bert[start])
                        assertEquals(1f, bert[start + BertAlign.DIM - 1])
                    }
                    offset += count
                }
                is SpeechSegment.English -> {
                    for (row in 0 until segment.count) {
                        val start = (offset + row) * BertAlign.DIM
                        for (col in 0 until BertAlign.DIM) {
                            assertEquals(0f, bert[start + col])
                        }
                    }
                    offset += segment.count
                }
            }
        }
        assertEquals(spoken.ids.size, offset)
    }

    @Test
    fun mismatchedChineseFeaturesLeaveThatSegmentZero() {
        val spoken = mixedSpeak("Hello世界")
        val bert = MixedBert.assemble(spoken, ready = true) { FloatArray(3) }
        assertEquals(spoken.ids.size * BertAlign.DIM, bert.size)
        assertTrue(bert.all { it == 0f })
    }

    @Test
    fun pureChineseStillFillsEveryRow() {
        val spoken = mixedSpeak("今天天气不错。")
        assertEquals(1, spoken.segments.size)
        assertTrue(spoken.segments.single() is SpeechSegment.Chinese)
        val bert = MixedBert.assemble(spoken, ready = true) { result ->
            FloatArray(result.ids.size * BertAlign.DIM) { index -> (index / BertAlign.DIM + 1).toFloat() }
        }
        assertEquals(spoken.ids.size * BertAlign.DIM, bert.size)
        for (row in spoken.ids.indices) {
            assertEquals((row + 1).toFloat(), bert[row * BertAlign.DIM])
        }
    }

    private fun mixedSpeak(text: String): SpokenText {
        val files = G2pFiles.fromDirectory(assets())
        return MixedSpeech(ChineseFrontend(files), EnglishG2p(files)).speak(text)
    }

    private fun assets(): File = listOf(
        File("src/main/assets/g2p"),
        File("app/src/main/assets/g2p"),
        File("android/app/app/src/main/assets/g2p"),
    ).first { it.isDirectory }
}
