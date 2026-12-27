package com.genie.tts.speech.g2p

internal sealed class TextChunk {
    class Han(val text: String) : TextChunk()
    class En(val word: String, val possessive: Boolean) : TextChunk()
}

/** Cuts letter runs out of mixed text. Contractions and dotted initials stay in one English word. */
internal object LanguageSplit {
    fun split(text: String): List<TextChunk> {
        if (text.isEmpty()) return emptyList()
        val folded = foldLetters(text)
        val out = ArrayList<TextChunk>()
        var index = 0
        while (index < folded.length) {
            if (isLetter(folded[index])) {
                val start = index
                index = readWord(folded, index)
                var possessive = false
                if (isPossessive(folded, index)) {
                    possessive = true
                    index += 2
                }
                out.add(TextChunk.En(folded.substring(start, index - if (possessive) 2 else 0), possessive))
            } else {
                val start = index
                while (index < folded.length && !isLetter(folded[index])) index += 1
                out.add(TextChunk.Han(folded.substring(start, index)))
            }
        }
        return out
    }

    fun hasEnglish(text: String): Boolean = split(text).any { it is TextChunk.En }

    private fun readWord(text: String, start: Int): Int {
        val dotted = readDottedInitialism(text, start)
        if (dotted > start) return dotted
        var index = start
        while (index < text.length && isLetter(text[index])) index += 1
        while (index < text.length && text[index] == '-' && index + 1 < text.length && isLetter(text[index + 1])) {
            index += 1
            while (index < text.length && isLetter(text[index])) index += 1
        }
        return readContraction(text, index)
    }

    /** U.S.A / e.g. stay one token. Trailing sentence dots stay outside. */
    private fun readDottedInitialism(text: String, start: Int): Int {
        if (!isSingleLetter(text, start)) return start
        var index = start
        var sawDot = false
        while (index + 2 < text.length && text[index + 1] == '.' && isSingleLetter(text, index + 2)) {
            index += 2
            sawDot = true
        }
        if (!sawDot) return start
        index += 1
        return index
    }

    private fun isSingleLetter(text: String, index: Int): Boolean {
        if (index >= text.length || !isLetter(text[index])) return false
        return index + 1 == text.length || !isLetter(text[index + 1])
    }

    /** Keep I'm / don't / you're in one word. `'s` stays on the possessive path. */
    private fun readContraction(text: String, index: Int): Int {
        if (index >= text.length || !isApostrophe(text[index])) return index
        val suffix = contractionSuffix(text, index + 1) ?: return index
        if (suffix == "s") return index
        if (suffix == "t" && (index == 0 || text[index - 1].lowercaseChar() != 'n')) return index
        val end = index + 1 + suffix.length
        if (end < text.length && isLetter(text[end])) return index
        return end
    }

    private fun contractionSuffix(text: String, start: Int): String? {
        if (start >= text.length) return null
        val rest = text.substring(start).lowercase()
        return CONTRACTION_SUFFIXES.firstOrNull { rest.startsWith(it) }
    }

    private fun isApostrophe(ch: Char): Boolean = ch == '\'' || ch == '’'

    private fun isPossessive(text: String, index: Int): Boolean {
        if (index + 1 >= text.length) return false
        val mark = text[index]
        if (mark != '\'' && mark != '’') return false
        if (!text[index + 1].equals('s', ignoreCase = true)) return false
        return index + 2 == text.length || !isLetter(text[index + 2])
    }

    private fun foldLetters(text: String): String = buildString(text.length) {
        for (ch in text) {
            val code = ch.code
            when {
                code in 0xFF21..0xFF3A || code in 0xFF41..0xFF5A -> append((code - 65248).toChar())
                ch == '’' || ch == '‘' || ch == '＇' -> append('\'')
                else -> append(ch)
            }
        }
    }

    private fun isLetter(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z'

    private val CONTRACTION_SUFFIXES = listOf("re", "ve", "ll", "m", "d", "t", "s")
}
