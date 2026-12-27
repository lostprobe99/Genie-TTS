package com.genie.tts.speech.g2p

/**
 * 机上英文 G2P，对齐 EnglishG2P._query_word：
 * CMU → 全大写先拆词，拆不开再按字母读 → 首字母大写查人名词典 → 所有格 → 连字符 → 词频拆词 → 神经网络猜读。
 * 同形异音沿用主线表；没有词性标注时用备用读音。
 */
class EnglishG2p(
    files: G2pFiles,
    private val onUnknownPhones: ((word: String, dropped: List<String>, kept: Int) -> Unit)? = null,
) {
    private val symbolAt: List<String>
    private val symbolId = HashMap<String, Int>()
    private val cmu = HashMap<String, List<String>>()
    private val names = HashMap<String, List<String>>()
    private val homographs = HashMap<String, Homograph>()
    private val segmenter = WordSegment(files)
    private val neural = EnglishNeuralG2p(files)

    init {
        val namesList = ArrayList<String>()
        files.lines("symbols.txt").forEachIndexed { index, symbol ->
            symbolId[symbol] = index
            namesList.add(symbol)
        }
        symbolAt = namesList
        loadDict(files, "cmudict.txt", cmu)
        loadDict(files, "engdict_hot.txt", cmu)
        loadDict(files, "namedict.txt", names)
        for (word in DROPPED) cmu.remove(word)
        homographs["read"] = Homograph(listOf("R", "EH1", "D"), listOf("R", "IY1", "D"), "VBD")
        homographs["complex"] = Homograph(
            listOf("K", "AH0", "M", "P", "L", "EH1", "K", "S"),
            listOf("K", "AA1", "M", "P", "L", "EH0", "K", "S"),
            "JJ",
        )
        homographs["lead"] = Homograph(listOf("L", "IY1", "D"), listOf("L", "EH1", "D"), "NN")
        homographs["presents"] = Homograph(
            listOf("P", "R", "IY0", "Z", "EH1", "N", "T", "S"),
            listOf("P", "R", "EH1", "Z", "AH0", "N", "T", "S"),
            "VBZ",
        )
    }

    fun pronounce(
        word: String,
        possessive: Boolean = false,
        spellBesideDigits: Boolean = false,
    ): IntArray {
        val phones = pronouncePhones(word, spellBesideDigits).toMutableList()
        if (possessive && phones.isNotEmpty()) {
            phones += possessiveEnding(phones.last())
        }
        return toIds(original = word, phones = phones)
    }

    /**
     * 只保留 symbols.txt 里有的音素，对齐 EnglishG2P.replace_phs。
     * `'` 改成 `-`。对不上的音素逐个丢掉，不整词丢弃。
     */
    internal fun toIds(original: String, phones: List<String>): IntArray {
        if (phones.isEmpty()) return IntArray(0)
        val ids = ArrayList<Int>(phones.size)
        val dropped = ArrayList<String>()
        for (phone in phones) {
            val mapped = if (phone == "'") "-" else phone
            val id = symbolId[mapped]
            if (id != null) ids.add(id) else dropped.add(phone)
        }
        if (dropped.isNotEmpty()) {
            onUnknownPhones?.invoke(original, dropped, ids.size)
        }
        return ids.toIntArray()
    }

    /** [word] 在 CMU 里有第一条读音时为真。热词已并入，丢掉的词条不算。 */
    fun inDictionary(word: String): Boolean = word.lowercase() in cmu

    private fun pronouncePhones(original: String, spellBesideDigits: Boolean): List<String> {
        val word = original.lowercase()
        if (!spellBesideDigits && word !in cmu && isShortVowelless(word)) {
            val spelled = spellLetters(original)
            if (spelled.isNotEmpty()) return spelled
        }
        return queryWord(original, spellBesideDigits)
    }

    private fun queryWord(original: String, spellBesideDigits: Boolean = false): List<String> {
        val word = original.lowercase()
        if (spellBesideDigits && isAllCapsLetters(original)) {
            val spelled = spellLetters(original)
            if (spelled.isNotEmpty()) return spelled
        }
        if (spellBesideDigits && isShortLetterChunk(original)) {
            val spelled = spellLetters(original)
            if (spelled.isNotEmpty()) return spelled
        }
        val homograph = homographs[word]
        if (homograph != null) {
            // 没有带上词性标注，默认用备用读音。
            return homograph.alt
        }
        pronounceDotted(word)?.let { return it }
        cmu[word]?.let {
            if (original == "A") return listOf("AH0")
            return it
        }
        if (spellBesideDigits && isLetterChunk(original)) {
            val spelled = spellLetters(original)
            if (spelled.isNotEmpty()) return spelled
        }
        if (isAllCapsLetters(original)) {
            pronounceSegments(word)?.let { return it }
            val spelled = spellLetters(original)
            if (spelled.isNotEmpty()) return spelled
        }
        if (isTitleCase(original) && word in names) {
            return names.getValue(word)
        }
        if (word.endsWith("'s") && word.length > 2) {
            val base = queryWord(original.dropLast(2))
            if (base.isNotEmpty()) return base + possessiveEnding(base.last())
        }
        if ('-' in word && word.length > 1) {
            val parts = word.split('-').filter { it.isNotEmpty() }
            if (parts.size > 1) {
                val joined = parts.flatMap { queryWord(it) }
                if (joined.isNotEmpty()) return joined
            }
        }
        pronounceSegments(word)?.let { return it }
        return cleanPredicted(neural.predict(original))
    }

    /** 词频表能拆成两段以上时，才按拆开的词来读。 */
    private fun pronounceSegments(word: String): List<String>? {
        val segments = segmenter.segment(word)
        if (segments.size <= 1 || segments.joinToString("") != word) return null
        val joined = segments.flatMap { queryWord(it) }
        return joined.ifEmpty { null }
    }

    /**
     * U.S.A. / U.K. 有带点词条时用带点读音。
     * 两个字母的写法不回退成连写词：`us` 不是 U.S.。
     */
    private fun pronounceDotted(word: String): List<String>? {
        if (!isDottedInitialism(word)) return null
        val core = word.trimEnd('.')
        cmu["$core."]?.let { return it }
        val letters = core.filter { it in 'a'..'z' }
        if (letters.length >= 3) {
            cmu[letters]?.let { return it }
        }
        val spelled = spellLetters(letters.uppercase())
        return spelled.ifEmpty { null }
    }

    private fun isDottedInitialism(word: String): Boolean {
        val core = word.trimEnd('.')
        if ('.' !in core) return false
        val parts = core.split('.')
        return parts.size >= 2 && parts.all { it.length == 1 && it[0] in 'a'..'z' }
    }

    /** 按字母逐个读。全大写且词典没有时走这条。 */
    private fun spellLetters(original: String): List<String> {
        val phones = ArrayList<String>()
        for (ch in original) {
            val part = queryWord(ch.toString())
            if (part.isEmpty()) return emptyList()
            phones.addAll(part)
        }
        return phones
    }

    private fun cleanPredicted(phones: List<String>): List<String> {
        val undesired = setOf(" ", "<pad>", "UW", "</s>", "<s>")
        return phones.mapNotNull { phone ->
            when {
                phone in undesired -> null
                phone == "<unk>" -> "UNK"
                phone == "'" -> "-"
                else -> phone
            }
        }
    }

    private fun possessiveEnding(last: String): List<String> = when (last) {
        "S", "Z", "SH", "ZH", "CH", "JH" -> listOf("AH0", "Z")
        "P", "T", "K", "F", "TH" -> listOf("S")
        else -> listOf("Z")
    }

    private fun loadDict(files: G2pFiles, name: String, target: HashMap<String, List<String>>) {
        files.forEachLine(name) { line ->
            if (line.startsWith("#")) return@forEachLine
            val tab = line.indexOf('\t')
            if (tab <= 0) return@forEachLine
            val phones = line.substring(tab + 1).split(' ').filter { it.isNotEmpty() }
            if (phones.isEmpty()) return@forEachLine
            target[line.substring(0, tab).lowercase()] = phones
        }
    }

    private data class Homograph(val match: List<String>, val alt: List<String>, val pos: String)

    companion object {
        private val DROPPED = listOf("ae", "ai", "ar", "ios", "hud", "os")

        private fun isAllCapsLetters(text: String): Boolean =
            text.length >= 2 && text.all { it in 'A'..'Z' }

        private fun isLetterChunk(text: String): Boolean =
            text.isNotEmpty() && text.all { it in 'A'..'Z' || it in 'a'..'z' }

        /** mt7981 / 7nm：紧挨数字的一到两个字母按字母读。 */
        private fun isShortLetterChunk(text: String): Boolean =
            text.length in 1..2 && isLetterChunk(text)

        /** ppt / txt：词典没有、又短又没有元音的字母串按字母读。 */
        private fun isShortVowelless(word: String): Boolean =
            word.length in 2..4 && word.all { it in 'a'..'z' } && word.none { it in "aeiou" }

        /** 对齐 Python str.istitle()，供人名词典查找。 */
        private fun isTitleCase(text: String): Boolean {
            var seenCased = false
            var previousCased = false
            for (ch in text) {
                if (!ch.isLetter()) {
                    previousCased = false
                    continue
                }
                if (ch.isUpperCase()) {
                    if (previousCased) return false
                    seenCased = true
                    previousCased = true
                } else {
                    if (!previousCased) return false
                    seenCased = true
                    previousCased = true
                }
            }
            return seenCased
        }
    }
}
