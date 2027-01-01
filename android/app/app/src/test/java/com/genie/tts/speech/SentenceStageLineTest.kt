package com.genie.tts.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SentenceStageLineTest {
    @Test
    fun stageLineKeepsAsciiSeparatorsAndEachStage() {
        val line = sentenceStageLine(
            sentence = 1,
            g2pMs = 200,
            prosodyMs = 800,
            encoderMs = 300,
            firstStageMs = 100,
            decoderMs = 5800,
            vocoderMs = 4800,
        )
        assertEquals(
            "第 1 句 阶段 | 读音 0.2秒 | 韵律 0.8秒 | encoder 0.3秒 | first-stage 0.1秒 | 解码 5.8秒 | 声码器 4.8秒",
            line,
        )
        assertFalse(line.contains("·"))
        assertFalse(line.contains("、"))
    }
}
