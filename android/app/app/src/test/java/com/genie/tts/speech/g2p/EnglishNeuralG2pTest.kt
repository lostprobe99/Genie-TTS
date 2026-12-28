package com.genie.tts.speech.g2p

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class EnglishNeuralG2pTest {
    @Test
    fun loadsNamedCheckpointWeights() {
        val neural = EnglishNeuralG2p(G2pFiles.fromDirectory(assets()))
        assertTrue(neural.predict("hello").isNotEmpty())
    }

    @Test
    fun rejectsLeftoverWeightBytes() {
        try {
            EnglishNeuralG2p(filesWithBin { it + byteArrayOf(0, 0, 0, 0) })
            fail("多出来的权重字节应当失败")
        } catch (error: com.genie.tts.core.AppFailure.Shown) {
            assertTrue(error.message!!.contains("没有读完"))
        }
    }

    @Test
    fun rejectsShortWeightFile() {
        try {
            EnglishNeuralG2p(filesWithBin { it.copyOf(it.size - 4) })
            fail("短了的权重文件应当失败")
        } catch (error: com.genie.tts.core.AppFailure.Shown) {
            assertTrue(error.message!!.contains("长度不够"))
        }
    }

    private fun filesWithBin(edit: (ByteArray) -> ByteArray): G2pFiles {
        val dir = assets()
        return G2pFiles { name ->
            val bytes = File(dir, name).readBytes()
            ByteArrayInputStream(if (name == "eng_g2p_f32.bin") edit(bytes) else bytes)
        }
    }

    private fun assets(): File = listOf(
        File("src/main/assets/g2p"),
        File("app/src/main/assets/g2p"),
        File("android/app/app/src/main/assets/g2p"),
    ).first { it.isDirectory }
}
