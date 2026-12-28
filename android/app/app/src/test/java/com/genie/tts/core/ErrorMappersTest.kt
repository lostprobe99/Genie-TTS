package com.genie.tts.core

import com.genie.tts.speech.RefMismatch
import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorMappersTest {
    @Test
    fun packProblemsShareOneSentence() {
        val error = AppFailure.PackIncomplete("角色包缺少 vits_fp32.onnx")
        assertEquals("角色模型包不完整，请重新导入", uiText(error))
        assertEquals("该句合成失败", sentenceUiText(IllegalStateException("打不开")))
        assertEquals("角色模型包不完整，请重新导入", sentenceUiText(error))
        assertEquals(503, httpFailure(error).status)
        assertEquals("character pack is incomplete", httpFailure(error).message)
        assertEquals("角色包不完整 角色包缺少 vits_fp32.onnx", failureLog(error))
    }

    @Test
    fun chineseMessagesStayVisible() {
        val error = IllegalStateException("显示名称不能为空")
        assertEquals("显示名称不能为空", uiText(error))
        assertEquals("显示名称不能为空", failureLog(error))
        val missing = IllegalStateException("无法读取朗读资源 g2p/cmudict.txt")
        assertEquals("无法读取朗读资源 g2p/cmudict.txt", uiText(missing))
        assertEquals("无法读取朗读资源 g2p/cmudict.txt", failureLog(missing))
    }

    @Test
    fun referenceMismatchHasItsOwnSentence() {
        assertEquals(
            "参考音素与角色模型包原文不一致，请重新导入该角色",
            uiText(RefMismatch()),
        )
    }
}
