package com.genie.tts.speech.g2p

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MixedSpeechTest {
    @Test
    fun splitsWordsHyphensAndPossessives() {
        val chunks = LanguageSplit.split("我喜欢 Apple's state-of-the-art。")
        assertEquals(5, chunks.size)
        assertEquals("我喜欢 ", (chunks[0] as TextChunk.Han).text)
        val owned = chunks[1] as TextChunk.En
        assertEquals("Apple", owned.word)
        assertTrue(owned.possessive)
        assertEquals(" ", (chunks[2] as TextChunk.Han).text)
        val hyphen = chunks[3] as TextChunk.En
        assertEquals("state-of-the-art", hyphen.word)
        assertEquals("。", (chunks[4] as TextChunk.Han).text)
        assertEquals("Apple", (LanguageSplit.split("Ａpple").single() as TextChunk.En).word)
    }

    @Test
    fun splitsNasaAndNoDot() {
        val nasa = LanguageSplit.split("NASA")
        assertEquals(1, nasa.size)
        assertEquals("NASA", (nasa.single() as TextChunk.En).word)

        val numbered = LanguageSplit.split("No. 5")
        assertEquals(2, numbered.size)
        assertEquals("No", (numbered[0] as TextChunk.En).word)
        assertEquals(". 5", (numbered[1] as TextChunk.Han).text)
    }

    @Test
    fun contractionsAndDottedInitialsStayWhole() {
        val im = LanguageSplit.split("I'm").single() as TextChunk.En
        assertEquals("I'm", im.word)
        assertEquals("I'm", (LanguageSplit.split("I’m").single() as TextChunk.En).word)
        assertEquals("don't", (LanguageSplit.split("don't").single() as TextChunk.En).word)
        assertEquals("you're", (LanguageSplit.split("you're").single() as TextChunk.En).word)
        val owned = LanguageSplit.split("Apple's").single() as TextChunk.En
        assertEquals("Apple", owned.word)
        assertTrue(owned.possessive)

        val usa = LanguageSplit.split("U.S.A.")
        assertEquals("U.S.A", (usa[0] as TextChunk.En).word)
        assertEquals(".", (usa[1] as TextChunk.Han).text)
        assertEquals("No", (LanguageSplit.split("No. 5")[0] as TextChunk.En).word)
    }

    @Test
    fun contractionsAndDottedInitialsUseDictionary() {
        val english = EnglishG2p(G2pFiles.fromDirectory(assets()))
        assertArrayEquals(ids("AY1", "M"), english.pronounce("I'm"))
        assertArrayEquals(ids("D", "OW1", "N", "T"), english.pronounce("don't"))
        assertArrayEquals(ids("Y", "UH1", "R"), english.pronounce("you're"))
        assertArrayEquals(english.pronounce("USA"), english.pronounce("U.S.A"))
        assertArrayEquals(ids("Y", "UW2", "EH1", "S"), english.pronounce("U.S"))
        assertFalse(english.pronounce("U.S").contentEquals(english.pronounce("us")))
    }

    @Test
    fun lexiconUsesDictionaryPossessiveAndHyphen() {
        val english = EnglishG2p(G2pFiles.fromDirectory(assets()))
        assertArrayEquals(ids("AE1", "P", "AH0", "L"), english.pronounce("Apple"))
        assertArrayEquals(ids("AE1", "P", "AH0", "L", "Z"), english.pronounce("Apple", possessive = true))
        assertArrayEquals(
            ids("S", "T", "EY2", "T", "AH0", "V", "DH", "IH0", "AA1", "R", "T"),
            english.pronounce("state-of-the-art"),
        )
        assertArrayEquals(ids("N", "AE1", "S", "AH0"), english.pronounce("NASA"))
        assertArrayEquals(ids("N", "OW1"), english.pronounce("No"))
        assertArrayEquals(ids("AY2", "T", "R", "IH2", "P", "L", "AH0", "IY1"), english.pronounce("IEEE"))
        assertArrayEquals(ids("Y", "UW2", "EH2", "S", "EY1"), english.pronounce("USA"))
    }

    @Test
    fun allCapsMissingFromDictionaryIsSpelled() {
        val english = EnglishG2p(G2pFiles.fromDirectory(assets()))
        assertArrayEquals(ids("P", "IY1", "P", "IY1", "T", "IY1"), english.pronounce("PPT"))
        assertArrayEquals(ids("S", "IY1", "T", "IY1", "OW1"), english.pronounce("CTO"))
        assertArrayEquals(ids("AY1", "S", "IY1"), english.pronounce("IC"))
        assertArrayEquals(ids("K", "Y", "UW1", "K", "Y", "UW1"), english.pronounce("QQ"))
        assertArrayEquals(ids("D", "IY1", "D", "IY1", "OW1", "EH1", "S"), english.pronounce("DDOS"))
        assertArrayEquals(ids("EH1", "N", "EH1", "K", "S", "JH", "IY1"), english.pronounce("NXG"))
        assertArrayEquals(ids("P", "IY1", "P", "IY1", "T", "IY1"), english.pronounce("ppt"))
        assertArrayEquals(ids("S", "IY1", "M", "EY1", "K"), english.pronounce("CMAKE"))
        assertArrayEquals(english.pronounce("cmake"), english.pronounce("CMAKE"))
        assertArrayEquals(english.pronounce("CMake"), english.pronounce("CMAKE"))
        assertArrayEquals(english.pronounce("dirclean"), english.pronounce("DIRCLEAN"))
        assertArrayEquals(ids("R", "AE1", "K", "S"), english.pronounce("RAX"))
        assertArrayEquals(
            ids("AA1", "R", "AH0", "EH1", "K", "S"),
            english.pronounce("RAX", spellBesideDigits = true),
        )
    }

    @Test
    fun allCapsBesideDigitsAreSpelledEvenIfInDictionary() {
        val files = G2pFiles.fromDirectory(assets())
        val chinese = ChineseFrontend(files)
        val english = EnglishG2p(files)
        val mixed = MixedSpeech(chinese, english)
        val spoken = mixed.speak("RAX3000M")
        val expected = chinese.phones("。").ids +
            english.pronounce("RAX", spellBesideDigits = true) +
            chinese.phones("3000").ids +
            english.pronounce("M")
        assertArrayEquals(expected, spoken.ids)
        assertArrayEquals(ids("R", "AE1", "K", "S"), english.pronounce("RAX"))
    }

    @Test
    fun unitsShortCodesAndVowellessAcronymsAreSpelled() {
        val files = G2pFiles.fromDirectory(assets())
        val chinese = ChineseFrontend(files)
        val english = EnglishG2p(files)
        val mixed = MixedSpeech(chinese, english)

        assertArrayEquals(
            chinese.phones("。").ids + chinese.phones("7").ids + english.pronounce("N") + english.pronounce("M"),
            mixed.speak("7nm").ids,
        )
        assertArrayEquals(
            chinese.phones("。").ids +
                english.pronounce("M") +
                english.pronounce("T") +
                chinese.phones("7981").ids,
            mixed.speak("mt7981").ids,
        )
        assertArrayEquals(ids("M", "AW1", "N", "T"), english.pronounce("mt"))
        assertArrayEquals(english.pronounce("win"), english.pronounce("win", spellBesideDigits = true))
        assertArrayEquals(
            chinese.phones("。").ids + english.pronounce("win") + chinese.phones("10").ids,
            mixed.speak("win10").ids,
        )
        assertArrayEquals(
            chinese.phones("。").ids + english.pronounce("iPhone") + chinese.phones("14").ids,
            mixed.speak("iPhone14").ids,
        )
        assertArrayEquals(ids("P", "IY1", "P", "IY1", "T", "IY1"), english.pronounce("ppt"))
        assertFalse(english.pronounce("arxiv").contentEquals(ids("EY1", "AA1", "R", "EH1", "K", "S", "AY1", "V", "IY1")))
    }

    @Test
    fun wordSegmentSplitsClearlove() {
        val english = EnglishG2p(G2pFiles.fromDirectory(assets()))
        assertArrayEquals(
            ids("K", "L", "IH1", "R", "L", "AH1", "V"),
            english.pronounce("clearlove"),
        )
    }

    @Test
    fun droppedAiIsNotDictionaryAy1() {
        val english = EnglishG2p(G2pFiles.fromDirectory(assets()))
        assertFalse(english.inDictionary("AI"))
        // 词典去掉整词后拆成 a + i，不再是原来的 AY1 整词。
        assertArrayEquals(ids("AH0", "AY1"), english.pronounce("AI"))
    }

    @Test
    fun unknownWordStillProducesPhones() {
        val english = EnglishG2p(G2pFiles.fromDirectory(assets()))
        assertTrue(english.pronounce("Qxjvz").isNotEmpty())
    }

    @Test
    fun pureChineseMatchesTheExistingFrontend() {
        val files = G2pFiles.fromDirectory(assets())
        val chinese = ChineseFrontend(files)
        val mixed = MixedSpeech(chinese, EnglishG2p(files))
        val text = "今天天气不错。"
        assertArrayEquals(chinese.infer(text).ids, mixed.speak(text).ids)
    }

    @Test
    fun unknownEnglishPhonesAreDroppedOneByOne() {
        val logs = ArrayList<Triple<String, List<String>, Int>>()
        val english = EnglishG2p(G2pFiles.fromDirectory(assets())) { word, dropped, kept ->
            logs.add(Triple(word, dropped, kept))
        }
        assertArrayEquals(
            ids("HH", "AH0", "L", "OW1"),
            english.toIds("hello", listOf("HH", "AH0", "ZZZ", "L", "OW1")),
        )
        assertEquals(listOf(Triple("hello", listOf("ZZZ"), 4)), logs)

        logs.clear()
        assertArrayEquals(IntArray(0), english.toIds("zzz", listOf("ZZZ", "QQQ")))
        assertEquals(listOf(Triple("zzz", listOf("ZZZ", "QQQ"), 0)), logs)

        logs.clear()
        assertArrayEquals(ids("-"), english.toIds("quote", listOf("'")))
        assertTrue(logs.isEmpty())
    }

    @Test
    fun englishWordIsInsertedBesideChinese() {
        val files = G2pFiles.fromDirectory(assets())
        val chinese = ChineseFrontend(files)
        val english = EnglishG2p(files)
        val mixed = MixedSpeech(chinese, english)
        val spoken = mixed.speak("我喜欢Apple。")
        val expected = chinese.phones("。我喜欢").ids + english.pronounce("Apple") + chinese.phones("。").ids
        assertArrayEquals(expected, spoken.ids)
        val englishSegments = spoken.segments.filterIsInstance<SpeechSegment.English>()
        assertEquals(1, englishSegments.size)
        assertEquals(english.pronounce("Apple").size, englishSegments.single().count)
    }

    @Test
    fun slashAndUnderscoreInMixedTextArePauses() {
        val files = G2pFiles.fromDirectory(assets())
        val chinese = ChineseFrontend(files)
        val english = EnglishG2p(files)
        val mixed = MixedSpeech(chinese, english)
        val symbols = File(assets(), "symbols.txt").readLines().filter { it.isNotEmpty() }

        val slash = mixed.speak("mediatek/filogic")
        val slashPhones = slash.ids.map { symbols[it] }
        assertFalse(slashPhones.contains("m") && slashPhones.contains("ei3"))
        assertTrue(slashPhones.contains(","))
        assertArrayEquals(
            chinese.phones("。").ids +
                english.pronounce("mediatek") +
                chinese.phones(",").ids +
                english.pronounce("filogic"),
            slash.ids,
        )

        val under = mixed.speak("hello_world")
        assertArrayEquals(
            chinese.phones("。").ids +
                english.pronounce("hello") +
                chinese.phones(",").ids +
                english.pronounce("world"),
            under.ids,
        )

        assertArrayEquals(
            chinese.infer("公里/小时").ids,
            mixed.speak("公里/小时").ids,
        )
        assertTrue(chinese.infer("公里/小时").phones.contains("m"))
    }

    private fun ids(vararg phones: String): IntArray {
        val symbols = HashMap<String, Int>()
        File(assets(), "symbols.txt").readLines().filter { it.isNotEmpty() }.forEachIndexed { index, line ->
            symbols[line] = index
        }
        return IntArray(phones.size) { symbols.getValue(phones[it]) }
    }

    private fun assets(): File = listOf(
        File("src/main/assets/g2p"),
        File("app/src/main/assets/g2p"),
        File("android/app/app/src/main/assets/g2p"),
    ).first { it.isDirectory }
}
