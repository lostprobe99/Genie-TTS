package com.genie.tts.speech.g2p

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MixedSpeechGoldenTest {
    @Test
    fun matchesGoldenPhonesAndIds() {
        val files = G2pFiles.fromDirectory(assets())
        val chinese = ChineseFrontend(files)
        val mixed = MixedSpeech(chinese, EnglishG2p(files))
        val symbols = symbols()
        val blocks = goldenFile().readText().trim().split(Regex("\n\n+"))
        assertEquals(10, blocks.size)
        var desktop = 0
        var android = 0
        for (block in blocks) {
            val lines = block.lines()
            val text = lines[0].removePrefix("TEXT ")
            val source = lines[1].removePrefix("SOURCE ")
            val expectedPhones = lines[2].removePrefix("PHONES ")
            val expectedIds = lines[3].removePrefix("IDS ").split(' ').map { it.toInt() }.toIntArray()
            val spoken = mixed.speak(text)
            val phones = spoken.ids.map { symbols[it] }
            assertEquals("$text phones", expectedPhones, phones.joinToString(" "))
            assertArrayEquals("$text ids", expectedIds, spoken.ids)
            assertEquals("$text bert rows", spoken.ids.size, MixedBert.phoneCount(spoken))
            when (source) {
                "desktop" -> desktop += 1
                "android" -> android += 1
                else -> throw AssertionError("unknown source $source")
            }
        }
        assertEquals(6, desktop)
        assertEquals(4, android)
        assertTrue(blocks.isNotEmpty())
    }

    private fun symbols(): List<String> =
        File(assets(), "symbols.txt").readLines().filter { it.isNotEmpty() }

    private fun goldenFile(): File = listOf(
        File("src/test/resources/golden_mixed_phones.txt"),
        File("app/src/test/resources/golden_mixed_phones.txt"),
        File("android/app/app/src/test/resources/golden_mixed_phones.txt"),
    ).first { it.isFile }

    private fun assets(): File = listOf(
        File("src/main/assets/g2p"),
        File("app/src/main/assets/g2p"),
        File("android/app/app/src/main/assets/g2p"),
    ).first { it.isDirectory }
}
