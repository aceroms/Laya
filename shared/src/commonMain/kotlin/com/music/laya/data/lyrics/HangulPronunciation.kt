package com.music.laya.data.lyrics

/**
 * Hangul spelling of how Japanese and Chinese lyrics are sung, for listeners
 * who read Hangul and want to sing along.
 *
 * It works from the Latin romanization [LyricsTranslation.romanize] already
 * fetches — Hepburn romaji for Japanese, Hanyu Pinyin for Chinese — so the
 * readings of kanji and hanzi come from the same place the Latin version's do;
 * this object only respells them. Latin words the original line already had
 * (English, mostly) are kept exactly as written, and so is any word that does
 * not read as romaji or pinyin.
 *
 * Japanese spelling follows the sing-along convention: aspirated rows (카, 타,
 * 파), つ as 츠, ん and っ as a ㄴ / ㅅ final, and a long vowel written out a
 * second time (토오쿄오) so every mora has its own syllable. Chinese follows the
 * standard Korean transcription of Mandarin (니하오, 워아이니).
 */
object HangulPronunciation {

    enum class Language { Japanese, Chinese }

    /** The language a romanization's detected source tag names, if it is one this can spell. */
    fun languageOf(sourceLanguage: String): Language? {
        val tag = sourceLanguage.trim().lowercase().replace('_', '-')
        return when {
            tag == "ja" || tag.startsWith("ja-") -> Language.Japanese
            tag == "zh" || tag.startsWith("zh-") -> Language.Chinese
            else -> null
        }
    }

    /** Kana or Han characters — the lines that get a Hangul spelling. */
    fun needsHangul(text: String): Boolean = text.any { it.isKana() || it.isHan() }

    fun hasKana(text: String): Boolean = text.any { it.isKana() }

    fun hasHangul(text: String): Boolean = text.any { it.isHangul() }

    /** Letters of a script that is none of Latin, Hangul, kana or Han (Cyrillic, Thai, …). */
    fun hasOtherScript(text: String): Boolean = text.any {
        it.isLetter() && !it.isLatin() && !it.isHangul() && !it.isKana() && !it.isHan()
    }

    /**
     * [romanized] (the Latin romanization of [original]) with its romaji or
     * pinyin words respelled in Hangul. Words [original] itself wrote in Latin
     * letters stay as they are, as does punctuation and spacing.
     *
     * Words that are neither — not in the original, yet not readable as romaji
     * or pinyin — also stay in Latin letters, and are added to [unread].
     */
    fun fromRomanized(
        original: String,
        romanized: String,
        language: Language,
        unread: MutableCollection<String>? = null,
    ): String {
        val ownLatin = HashSet<String>()
        forEachWord(original) { word -> ownLatin += word.lowercase() }
        val out = StringBuilder(romanized.length)
        var i = 0
        while (i < romanized.length) {
            val end = wordEnd(romanized, i)
            if (end == i) {
                out.append(romanized[i])
                i++
                continue
            }
            val word = romanized.substring(i, end)
            val spelled = if (word.lowercase() in ownLatin) {
                null
            } else {
                when (language) {
                    Language.Japanese -> romaji(word)
                    Language.Chinese -> pinyin(word)
                } ?: run {
                    unread?.add(word)
                    null
                }
            }
            out.append(spelled ?: word)
            i = end
        }
        return out.toString()
    }

    // ---------------------------------------------------------------- words

    private inline fun forEachWord(text: String, action: (String) -> Unit) {
        var i = 0
        while (i < text.length) {
            val end = wordEnd(text, i)
            if (end == i) {
                i++
            } else {
                action(text.substring(i, end))
                i = end
            }
        }
    }

    /** End of the Latin word starting at [start]; [start] itself when none starts there. */
    private fun wordEnd(text: String, start: Int): Int {
        if (!text[start].isLatin()) return start
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            i = when {
                c.isLatin() || c.isCombiningMark() -> i + 1
                // "kon'ya", "xi'an", "don't": an apostrophe between two letters.
                c.isApostrophe() && i + 1 < text.length && text[i + 1].isLatin() -> i + 1
                else -> return i
            }
        }
        return i
    }

    private fun Char.isApostrophe() = this == '\'' || this == '’'

    private fun Char.isCombiningMark() = code in 0x0300..0x036F

    private fun Char.isLatin(): Boolean = isLetter() && code.let {
        it <= 0x024F || it in 0x1E00..0x1EFF || it in 0xFF21..0xFF3A || it in 0xFF41..0xFF5A
    }

    private fun Char.isKana(): Boolean = code.let {
        it in 0x3041..0x309F || it in 0x30A1..0x30FA || it in 0x30FD..0x30FF ||
            it in 0x31F0..0x31FF || it in 0xFF66..0xFF9D
    }

    private fun Char.isHan(): Boolean = code.let {
        it in 0x4E00..0x9FFF || it in 0x3400..0x4DBF || it in 0xF900..0xFAFF || it == 0x3005 || it == 0x3007
    }

    private fun Char.isHangul(): Boolean = code.let {
        it in 0xAC00..0xD7A3 || it in 0x1100..0x11FF || it in 0x3130..0x318F
    }

    // --------------------------------------------------------------- hangul

    private const val SYLLABLE_BASE = 0xAC00
    private const val SYLLABLE_COUNT = 11172

    // Initial consonants, by their index in the Unicode syllable formula.
    private const val G = 0
    private const val N = 2
    private const val D = 3
    private const val R = 5
    private const val M = 6
    private const val B = 7
    private const val S = 9
    private const val SS = 10
    private const val SILENT = 11
    private const val J = 12
    private const val JJ = 13
    private const val CH = 14
    private const val K = 15
    private const val T = 16
    private const val P = 17
    private const val H = 18

    // Vowels.
    private const val A = 0
    private const val YA = 2
    private const val EO = 4
    private const val YEO = 6
    private const val E = 5
    private const val YE = 7
    private const val O = 8
    private const val WA = 9
    private const val YO = 12
    private const val U = 13
    private const val WO = 14
    private const val WE = 15
    private const val WI = 16
    private const val YU = 17
    private const val EU = 18
    private const val I = 20

    // Finals.
    private const val NO_FINAL = 0
    private const val FINAL_N = 4
    private const val FINAL_L = 8
    private const val FINAL_S = 19
    private const val FINAL_NG = 21

    private fun syllable(lead: Int, vowel: Int, final: Int = NO_FINAL): Char =
        (SYLLABLE_BASE + (lead * 21 + vowel) * 28 + final).toChar()

    /** Puts [final] under the last syllable; false when there is none, or it already has one. */
    private fun StringBuilder.addFinal(final: Int): Boolean {
        if (isEmpty()) return false
        val offset = last().code - SYLLABLE_BASE
        if (offset !in 0 until SYLLABLE_COUNT || offset % 28 != NO_FINAL) return false
        setCharAt(lastIndex, (last().code + final).toChar())
        return true
    }

    private fun Char.vowelIndex(): Int = ((code - SYLLABLE_BASE) % 588) / 28

    private fun Char.finalIndex(): Int = (code - SYLLABLE_BASE) % 28

    // ---------------------------------------------------------------- romaji

    private const val VOWELS = "aiueo"

    /** Consonant spellings, longest first so "sh" wins over "s". */
    private val ROMAJI_CONSONANTS = listOf(
        "sh" to S, "ch" to CH, "ts" to CH,
        "k" to K, "g" to G, "s" to S, "z" to J, "j" to J, "t" to T, "d" to D, "n" to N,
        "h" to H, "f" to H, "b" to B, "p" to P, "m" to M, "r" to R, "y" to SILENT, "w" to SILENT, "v" to B,
    )

    /** Consonants that take a "y" glide before the vowel: kya, nyu, ryo, … */
    private const val GLIDING = "kgnhbpmr"

    private fun plainVowel(v: Char): Int = when (v) {
        'a' -> A
        'i' -> I
        'u' -> U
        'e' -> E
        else -> O
    }

    private fun glideVowel(v: Char): Int = when (v) {
        'a' -> YA
        'u' -> YU
        'o' -> YO
        'e' -> YE
        else -> I
    }

    private fun romajiVowel(consonant: String, glide: Boolean, v: Char): Int = when {
        // す, ず, つ: the vowel is barely there; 스 / 즈 / 츠 is how it is sung.
        v == 'u' && (consonant == "s" || consonant == "z" || consonant == "ts") -> EU
        consonant == "sh" -> if (v == 'e') YE else glideVowel(v)
        consonant == "ch" || consonant == "j" -> if (v == 'e') E else glideVowel(v)
        consonant == "y" -> glideVowel(v)
        consonant == "w" -> when (v) {
            'a' -> WA
            'i' -> WI
            'e' -> WE
            'o' -> O // を
            else -> U
        }
        consonant == "f" -> when (v) {
            'a' -> WA
            'i' -> WI
            'e' -> WE
            'o' -> WO
            else -> U // ふ
        }
        glide -> glideVowel(v)
        else -> plainVowel(v)
    }

    /** Lower case, with a macron or circumflex vowel written twice; null for anything else. */
    private fun foldRomaji(word: String): String? {
        val out = StringBuilder(word.length + 4)
        for (c in word.lowercase()) {
            when (c) {
                in 'a'..'z', '\'', '’' -> out.append(c)
                'ā', 'â' -> out.append("aa")
                'ī', 'î' -> out.append("ii")
                'ū', 'û' -> out.append("uu")
                'ē', 'ê' -> out.append("ee")
                'ō', 'ô' -> out.append("oo")
                // A combining macron or circumflex after a vowel lengthens it.
                '̄', '̂' -> out.lastOrNull()?.takeIf { it in VOWELS }?.let(out::append) ?: return null
                else -> return null
            }
        }
        return out.toString()
    }

    /** ん: an "n" not starting a syllable, or Hepburn's "m" before b / p / m. */
    private fun isSyllabicN(s: String, i: Int): Boolean {
        val next = s.getOrNull(i + 1)
        return when (s[i]) {
            'n' -> next == null || next.isApostrophe() || (next !in VOWELS && next != 'y')
            'm' -> i > 0 && next != null && next in "bpm"
            else -> false
        }
    }

    /** っ: a doubled consonant (kk, tt, …), or "tch" / "cch" / "tts". */
    private fun isGeminate(s: String, i: Int): Boolean {
        val c = s[i]
        if (c in VOWELS || c == 'n' || c.isApostrophe()) return false
        val next = s.getOrNull(i + 1) ?: return false
        return next == c ||
            ((c == 't' || c == 'c') && s.startsWith("ch", i + 1)) ||
            (c == 't' && s.startsWith("ts", i + 1))
    }

    /** One romaji word as Hangul, or null when it does not read as romaji. */
    internal fun romaji(word: String): String? {
        val s = foldRomaji(word) ?: return null
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isApostrophe() -> i++
                isSyllabicN(s, i) -> {
                    if (!out.addFinal(FINAL_N)) out.append(syllable(SILENT, EU, FINAL_NG)) // a lone ん is hummed: 응
                    i++
                }
                isGeminate(s, i) -> {
                    out.addFinal(FINAL_S)
                    i++
                }
                c in VOWELS -> {
                    out.append(syllable(SILENT, plainVowel(c)))
                    i++
                }
                else -> {
                    val (consonant, lead) = ROMAJI_CONSONANTS.firstOrNull { s.startsWith(it.first, i) } ?: return null
                    var j = i + consonant.length
                    val glide = consonant.length == 1 && consonant[0] in GLIDING && s.getOrNull(j) == 'y'
                    if (glide) j++
                    val v = s.getOrNull(j)?.takeIf { it in VOWELS } ?: return null
                    out.append(syllable(lead, romajiVowel(consonant, glide, v)))
                    i = j + 1
                }
            }
        }
        return out.toString().ifEmpty { null }
    }

    // ---------------------------------------------------------------- pinyin

    /** Pinyin initials, two-letter ones first; y and w are spelling, not sound. */
    private val PINYIN_INITIALS = listOf(
        "zh" to J, "ch" to CH, "sh" to S,
        "b" to B, "p" to P, "m" to M, "f" to P, "d" to D, "t" to T, "n" to N, "l" to R,
        "g" to G, "k" to K, "h" to H, "j" to J, "q" to CH, "x" to S, "r" to R,
        "z" to JJ, "c" to CH, "s" to SS, "y" to SILENT, "w" to SILENT,
    )

    /** Finals as spelled, longest first. "v" stands for ü. */
    private val PINYIN_FINALS = listOf(
        "iang", "iong", "uang", "ueng",
        "uai", "uan", "iao", "ian", "ang", "eng", "ong", "ing",
        "ai", "ei", "ao", "ou", "an", "en", "er", "ia", "ie", "iu", "in", "ua", "uo", "ui", "un", "ue", "ve",
        "a", "o", "e", "i", "u", "v",
    )

    private val RETROFLEX_OR_DENTAL = setOf("zh", "ch", "sh", "r", "z", "c", "s")
    private val PALATAL = setOf("j", "q", "x")

    /** Whether [initial] + [final] is a syllable Mandarin has, roughly — enough to segment words. */
    private fun pinyinAllowed(initial: String, final: String): Boolean =
        // "er" stands alone: "geren" is ge + ren, not ger + en.
        if (final == "er") initial.isEmpty() else pinyinAllowedAfter(initial, final)

    private fun pinyinAllowedAfter(initial: String, final: String): Boolean = when (initial) {
        "" -> final in setOf("a", "o", "e", "ai", "ei", "ao", "ou", "an", "en", "ang", "eng", "er")
        "y" -> final in setOf("a", "an", "ang", "ao", "e", "i", "in", "ing", "o", "ong", "ou", "u", "uan", "ue", "un")
        "w" -> final in setOf("a", "ai", "an", "ang", "ei", "en", "eng", "o", "u")
        in PALATAL -> final.startsWith("i") || final in setOf("u", "ue", "uan", "un")
        in RETROFLEX_OR_DENTAL -> (final == "i" || !final.startsWith("i")) && !final.startsWith("v")
        "g", "k", "h" -> !final.startsWith("i") && !final.startsWith("v") && final != "o"
        "b", "p", "m", "f" -> final.length == 1 && final != "v" ||
            final in setOf("ai", "ei", "ao", "ou", "an", "en", "ang", "eng", "ia", "ie", "iao", "ian", "in", "ing", "iu")
        "d", "t" -> !final.startsWith("v")
        else -> true // n, l
    }

    private fun foldPinyin(word: String): String? {
        val out = StringBuilder(word.length)
        for (c in word.lowercase()) {
            when (c) {
                in 'a'..'z', '\'', '’' -> out.append(c)
                'ā', 'á', 'ǎ', 'à' -> out.append('a')
                'ē', 'é', 'ě', 'è', 'ê' -> out.append('e')
                'ī', 'í', 'ǐ', 'ì' -> out.append('i')
                'ō', 'ó', 'ǒ', 'ò' -> out.append('o')
                'ū', 'ú', 'ǔ', 'ù' -> out.append('u')
                'ü', 'ǖ', 'ǘ', 'ǚ', 'ǜ' -> out.append('v')
                // Combining tone marks carry nothing for Hangul; a diaeresis makes u into ü.
                '̀', '́', '̄', '̌' -> Unit
                '̈' -> if (out.lastOrNull() == 'u') out.setCharAt(out.lastIndex, 'v') else return null
                else -> return null
            }
        }
        return out.toString()
    }

    /** One pinyin word (one or more syllables) as Hangul, or null when it does not read as pinyin. */
    internal fun pinyin(word: String): String? {
        val s = foldPinyin(word) ?: return null
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i].isApostrophe()) {
                i++
                continue
            }
            val match = PINYIN_INITIALS.asSequence().plus("" to SILENT)
                .filter { (initial, _) -> s.startsWith(initial, i) }
                .firstNotNullOfOrNull { (initial, lead) ->
                    PINYIN_FINALS.firstOrNull { final ->
                        s.startsWith(final, i + initial.length) && pinyinAllowed(initial, final)
                    }?.let { final -> Triple(initial, lead, final) }
                }
            if (match == null) {
                // 儿化: a trailing r rolls into the syllable before it.
                if (s[i] == 'r' && out.addFinal(FINAL_L)) {
                    i++
                    continue
                }
                return null
            }
            val (initial, lead, final) = match
            out.append(pinyinSyllable(initial, lead, final))
            i += initial.length + final.length
        }
        return out.toString().ifEmpty { null }
    }

    private fun pinyinSyllable(initial: String, lead: Int, spelled: String): String {
        // Undo the spelling conventions, leaving the sound: yan → ian, wei → uei, ju → jü, liu → liou.
        val final = when {
            initial == "y" -> when {
                spelled.startsWith("u") -> "v" + spelled.drop(1)
                spelled.startsWith("i") -> spelled
                else -> "i$spelled"
            }
            initial == "w" -> if (spelled == "u") "u" else "u$spelled"
            initial in PALATAL && spelled.startsWith("u") -> "v" + spelled.drop(1)
            spelled == "ue" -> "ve"
            else -> spelled
        }.let {
            when (it) {
                "iu" -> "iou"
                "ui" -> "uei"
                "un" -> "uen"
                else -> it
            }
        }
        val hasInitial = initial.isNotEmpty() && initial != "y" && initial != "w"
        val parts: List<Pair<Int, Int>> = when (final) {
            "i" -> listOf((if (initial in RETROFLEX_OR_DENTAL) EU else I) to NO_FINAL)
            "uei" -> if (hasInitial) listOf(U to NO_FINAL, I to NO_FINAL) else listOf(WE to NO_FINAL, I to NO_FINAL)
            "uen" -> if (hasInitial) listOf(U to FINAL_N) else listOf(WO to FINAL_N)
            else -> FINAL_SOUNDS[final] ?: listOf(EO to NO_FINAL)
        }
        val out = StringBuilder()
        parts.forEachIndexed { index, (vowel, final2) ->
            if (index == 0) {
                // After ㅈ, ㅉ and ㅊ the y-glide is not written: 자, not 쟈.
                val plain = if (lead == J || lead == JJ || lead == CH) {
                    when (vowel) {
                        YA -> A
                        YE -> E
                        YO -> O
                        YU -> U
                        YEO -> EO
                        else -> vowel
                    }
                } else {
                    vowel
                }
                out.append(syllable(lead, plain, final2))
            } else {
                out.append(syllable(SILENT, vowel, final2))
            }
        }
        return out.toString()
    }

    /** The vowel (and final) of each syllable a pinyin final is written with in Hangul. */
    private val FINAL_SOUNDS: Map<String, List<Pair<Int, Int>>> = mapOf(
        "a" to listOf(A to NO_FINAL),
        "o" to listOf(O to NO_FINAL),
        "e" to listOf(EO to NO_FINAL),
        "ai" to listOf(A to NO_FINAL, I to NO_FINAL),
        "ei" to listOf(E to NO_FINAL, I to NO_FINAL),
        "ao" to listOf(A to NO_FINAL, O to NO_FINAL),
        "ou" to listOf(EO to NO_FINAL, U to NO_FINAL),
        "an" to listOf(A to FINAL_N),
        "en" to listOf(EO to FINAL_N),
        "ang" to listOf(A to FINAL_NG),
        "eng" to listOf(EO to FINAL_NG),
        "ong" to listOf(U to FINAL_NG),
        "er" to listOf(EO to FINAL_L),
        "ia" to listOf(YA to NO_FINAL),
        "io" to listOf(YO to NO_FINAL),
        "ie" to listOf(YE to NO_FINAL),
        "iao" to listOf(YA to NO_FINAL, O to NO_FINAL),
        "iou" to listOf(YU to NO_FINAL),
        "ian" to listOf(YE to FINAL_N),
        "in" to listOf(I to FINAL_N),
        "iang" to listOf(YA to FINAL_NG),
        "ing" to listOf(I to FINAL_NG),
        "iong" to listOf(YU to FINAL_NG),
        "u" to listOf(U to NO_FINAL),
        "ua" to listOf(WA to NO_FINAL),
        "uo" to listOf(WO to NO_FINAL),
        "uai" to listOf(WA to NO_FINAL, I to NO_FINAL),
        "uan" to listOf(WA to FINAL_N),
        "uang" to listOf(WA to FINAL_NG),
        "ueng" to listOf(WO to FINAL_NG),
        "v" to listOf(WI to NO_FINAL),
        "ve" to listOf(WE to NO_FINAL),
        "van" to listOf(WI to NO_FINAL, A to FINAL_N),
        "vn" to listOf(WI to FINAL_N),
    )
}
