package com.stmini.core.engine.tokenizer

import kotlin.math.ceil

/**
 * Zero-weight built-in subword tokenizer and Unicode state-machine pre-tokenizer.
 *
 * Designed specifically for Android ART / JVM with ZERO regex dependencies (100% ICU4C safe)
 * and ZERO bundled binary vocabularies:
 * - Pre-tokenizes English contractions (`'s`, `'t`, `'re`, `'ve`, `'m`, `'ll`, `'d`),
 *   leading-space Latin words (with CamelCase/subword splitting), 1-3 digit runs,
 *   whitespace/newline runs, punctuation & common code/JSON pairs, Emoji/surrogate sequences,
 *   and CJK Han / Japanese Kana / Korean Hangul / Cyrillic / Arabic scripts.
 * - Calibrates token compression per [TokenizerFamily] (e.g. high CJK efficiency for
 *   `QWEN`/`DEEPSEEK`/`GEMINI`/`O200K_BASE` vs multi-token CJK splits for `CL100K_BASE`,
 *   3-digit chunking for OpenAI/Llama3/Claude vs single-digit tokenization for Qwen/DeepSeek/Gemini/Mistral).
 * - Preserves strict monotonicity (`count(A + B) >= count(A)`) and supports accurate
 *   code-point-safe bidirectional trimming via [trimToTokens].
 */
object SubwordTokenizer {

    /** SillyTavern's canonical fallback constant (`BYTES_PER_TOKEN = 3.35`). */
    const val GUESSTIMATE_BYTES_PER_TOKEN: Double = 3.35

    enum class SegmentKind {
        CONTRACTION,
        LATIN_WORD,
        DIGITS,
        CJK_HAN,
        JAPANESE_KANA,
        KOREAN_HANGUL,
        CYRILLIC,
        ARABIC,
        OTHER_LETTER,
        NEWLINE,
        WHITESPACE,
        EMOJI,
        CJK_PUNCTUATION,
        PUNCTUATION,
    }

    data class TextSegment(
        val start: Int,
        val end: Int,
        val kind: SegmentKind,
        val hasLeadingSpace: Boolean = false,
    )

    private data class FamilyProfile(
        val digitsPerToken: Int,
        val cjkHanTokensPerChar: Double,
        val kanaTokensPerChar: Double,
        val hangulTokensPerChar: Double,
        val cyrillicTokensPerChar: Double,
        val arabicTokensPerChar: Double,
        val otherScriptTokensPerChar: Double,
        val cjkPunctTokensPerChar: Double,
        val emojiTokensPerUnit: Double,
        val latinSubwordSpan: Double,
        val indentSpacesPerToken: Int,
    )

    private val PROFILES: Map<TokenizerFamily, FamilyProfile> = mapOf(
        TokenizerFamily.O200K_BASE to FamilyProfile(
            digitsPerToken = 3,
            cjkHanTokensPerChar = 0.82,
            kanaTokensPerChar = 0.80,
            hangulTokensPerChar = 0.92,
            cyrillicTokensPerChar = 0.55,
            arabicTokensPerChar = 0.65,
            otherScriptTokensPerChar = 0.85,
            cjkPunctTokensPerChar = 1.00,
            emojiTokensPerUnit = 1.60,
            latinSubwordSpan = 5.2,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.CL100K_BASE to FamilyProfile(
            digitsPerToken = 3,
            cjkHanTokensPerChar = 1.55,
            kanaTokensPerChar = 1.35,
            hangulTokensPerChar = 1.85,
            cyrillicTokensPerChar = 1.05,
            arabicTokensPerChar = 1.25,
            otherScriptTokensPerChar = 1.40,
            cjkPunctTokensPerChar = 1.30,
            emojiTokensPerUnit = 2.40,
            latinSubwordSpan = 4.6,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.CLAUDE to FamilyProfile(
            digitsPerToken = 3,
            cjkHanTokensPerChar = 1.18,
            kanaTokensPerChar = 1.05,
            hangulTokensPerChar = 1.35,
            cyrillicTokensPerChar = 0.78,
            arabicTokensPerChar = 0.95,
            otherScriptTokensPerChar = 1.15,
            cjkPunctTokensPerChar = 1.05,
            emojiTokensPerUnit = 1.90,
            latinSubwordSpan = 4.9,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.GEMINI to FamilyProfile(
            digitsPerToken = 1,
            cjkHanTokensPerChar = 0.78,
            kanaTokensPerChar = 0.78,
            hangulTokensPerChar = 0.90,
            cyrillicTokensPerChar = 0.52,
            arabicTokensPerChar = 0.62,
            otherScriptTokensPerChar = 0.80,
            cjkPunctTokensPerChar = 0.95,
            emojiTokensPerUnit = 1.50,
            latinSubwordSpan = 5.2,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.LLAMA3 to FamilyProfile(
            digitsPerToken = 3,
            cjkHanTokensPerChar = 1.25,
            kanaTokensPerChar = 1.10,
            hangulTokensPerChar = 1.40,
            cyrillicTokensPerChar = 0.82,
            arabicTokensPerChar = 1.00,
            otherScriptTokensPerChar = 1.15,
            cjkPunctTokensPerChar = 1.10,
            emojiTokensPerUnit = 2.00,
            latinSubwordSpan = 4.8,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.QWEN to FamilyProfile(
            digitsPerToken = 1,
            cjkHanTokensPerChar = 0.66,
            kanaTokensPerChar = 0.78,
            hangulTokensPerChar = 1.20,
            cyrillicTokensPerChar = 0.78,
            arabicTokensPerChar = 0.90,
            otherScriptTokensPerChar = 1.10,
            cjkPunctTokensPerChar = 0.95,
            emojiTokensPerUnit = 1.80,
            latinSubwordSpan = 4.9,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.DEEPSEEK to FamilyProfile(
            digitsPerToken = 1,
            cjkHanTokensPerChar = 0.68,
            kanaTokensPerChar = 0.80,
            hangulTokensPerChar = 1.25,
            cyrillicTokensPerChar = 0.80,
            arabicTokensPerChar = 0.95,
            otherScriptTokensPerChar = 1.10,
            cjkPunctTokensPerChar = 0.95,
            emojiTokensPerUnit = 1.80,
            latinSubwordSpan = 4.9,
            indentSpacesPerToken = 4,
        ),
        TokenizerFamily.MISTRAL to FamilyProfile(
            digitsPerToken = 1,
            cjkHanTokensPerChar = 1.30,
            kanaTokensPerChar = 1.12,
            hangulTokensPerChar = 1.45,
            cyrillicTokensPerChar = 0.80,
            arabicTokensPerChar = 1.00,
            otherScriptTokensPerChar = 1.15,
            cjkPunctTokensPerChar = 1.10,
            emojiTokensPerUnit = 2.00,
            latinSubwordSpan = 4.7,
            indentSpacesPerToken = 4,
        ),
    )

    /**
     * SillyTavern-compatible UTF-8 byte-ratio estimator (`ceil(utf8Bytes / 3.35)`).
     */
    fun guesstimate(text: String): Int {
        if (text.isEmpty()) return 0
        val utf8Bytes = utf8ByteLength(text)
        return maxOf(1, ceil(utf8Bytes / GUESSTIMATE_BYTES_PER_TOKEN).toInt())
    }

    /**
     * Counts subword tokens for [text] calibrated to [family].
     *
     * Guaranteed properties:
     * - `countTokens("", family) == 0`
     * - `countTokens(nonEmpty, family) >= 1`
     * - Monotonic on string concatenation (`countTokens(a + b, family) >= countTokens(a, family)`).
     */
    fun countTokens(text: String, family: TokenizerFamily = TokenizerFamily.O200K_BASE): Int {
        if (text.isEmpty()) return 0
        if (family == TokenizerFamily.ESTIMATE) {
            return guesstimate(text)
        }
        val profile = PROFILES[family] ?: PROFILES.getValue(TokenizerFamily.O200K_BASE)
        val segments = preTokenize(text)
        var total = 0.0
        for (segment in segments) {
            total += scoreSegment(text, segment, profile)
        }
        return maxOf(1, ceil(total - 1e-9).toInt())
    }

    /**
     * Trims [text] so its token count under [family] (or optional custom [counter]) is at most [maxTokens].
     *
     * - When [fromStart] is `false` (default): trims excess tokens from the **end**, keeping the
     *   longest valid prefix of [text] that fits within [maxTokens].
     * - When [fromStart] is `true`: trims excess tokens from the **start**, keeping the
     *   longest valid suffix of [text] that fits within [maxTokens].
     *
     * Always aligns cuts to valid Unicode code-point boundaries (never splits UTF-16 surrogate pairs).
     */
    fun trimToTokens(
        text: String,
        maxTokens: Int,
        family: TokenizerFamily = TokenizerFamily.O200K_BASE,
        fromStart: Boolean = false,
        counter: ((String) -> Int)? = null,
    ): String {
        if (text.isEmpty() || maxTokens <= 0) return ""
        val measure: (String) -> Int = counter ?: { countTokens(it, family) }
        if (measure(text) <= maxTokens) return text

        return if (!fromStart) {
            trimKeepPrefix(text, maxTokens, measure)
        } else {
            trimKeepSuffix(text, maxTokens, measure)
        }
    }

    /**
     * State-machine Unicode pre-tokenizer matching tiktoken's structural split boundaries
     * without using regex patterns.
     */
    fun preTokenize(text: String): List<TextSegment> {
        val len = text.length
        if (len == 0) return emptyList()
        val segments = ArrayList<TextSegment>(maxOf(4, len / 4))
        var i = 0

        while (i < len) {
            val cp = Character.codePointAt(text, i)
            val charCount = Character.charCount(cp)

            // 1. Newline runs (\r\n, \n, \r)
            if (cp == '\n'.code || cp == '\r'.code) {
                val start = i
                i += charCount
                while (i < len) {
                    val next = text[i]
                    if (next == '\n' || next == '\r') i++ else break
                }
                segments.add(TextSegment(start, i, SegmentKind.NEWLINE))
                continue
            }

            // 2. Leading single space attached to a Latin/Cyrillic/Arabic/Other letter word
            if (cp == ' '.code && i + 1 < len) {
                val nextCp = Character.codePointAt(text, i + 1)
                val nextKind = classifyLetterKind(nextCp)
                if (nextKind == SegmentKind.LATIN_WORD ||
                    nextKind == SegmentKind.CYRILLIC ||
                    nextKind == SegmentKind.ARABIC ||
                    nextKind == SegmentKind.OTHER_LETTER
                ) {
                    val start = i
                    i = scanSameLetterRun(text, i + 1, nextKind)
                    segments.add(TextSegment(start, i, nextKind, hasLeadingSpace = true))
                    continue
                }
            }

            // 3. Horizontal whitespace runs
            if (isHorizontalSpace(cp)) {
                val start = i
                i += charCount
                while (i < len) {
                    val nextCp = Character.codePointAt(text, i)
                    if (isHorizontalSpace(nextCp)) {
                        // Leave a single trailing space before a Latin/word run so it attaches naturally
                        if (nextCp == ' '.code && i + 1 < len) {
                            val afterSpace = Character.codePointAt(text, i + 1)
                            val afterKind = classifyLetterKind(afterSpace)
                            if (afterKind == SegmentKind.LATIN_WORD ||
                                afterKind == SegmentKind.CYRILLIC ||
                                afterKind == SegmentKind.ARABIC ||
                                afterKind == SegmentKind.OTHER_LETTER
                            ) {
                                break
                            }
                        }
                        i += Character.charCount(nextCp)
                    } else {
                        break
                    }
                }
                segments.add(TextSegment(start, i, SegmentKind.WHITESPACE))
                continue
            }

            // 4. English contractions ('s, 't, 're, 've, 'm, 'll, 'd — case-insensitive)
            val contractionLen = matchEnglishContraction(text, i)
            if (contractionLen > 0) {
                segments.add(TextSegment(i, i + contractionLen, SegmentKind.CONTRACTION))
                i += contractionLen
                continue
            }

            // 5. Digits (grouped in runs; family profile handles 1 vs 3 digit chunking)
            if (isAsciiDigit(cp)) {
                val start = i
                i += charCount
                while (i < len && isAsciiDigit(text[i].code)) {
                    i++
                }
                segments.add(TextSegment(start, i, SegmentKind.DIGITS))
                continue
            }

            // 6. Emoji / pictograph sequences (including ZWJ / variation selector / skin tone modifiers)
            if (isEmojiStart(cp)) {
                val start = i
                i = scanEmojiCluster(text, i)
                segments.add(TextSegment(start, i, SegmentKind.EMOJI))
                continue
            }

            // 7. Letter runs by script family
            val letterKind = classifyLetterKind(cp)
            if (letterKind != null) {
                val start = i
                i = scanSameLetterRun(text, i, letterKind)
                segments.add(TextSegment(start, i, letterKind))
                continue
            }

            // 8. CJK punctuation
            if (isCjkPunctuation(cp)) {
                val start = i
                i += charCount
                segments.add(TextSegment(start, i, SegmentKind.CJK_PUNCTUATION))
                continue
            }

            // 9. ASCII / general punctuation & code operators
            val pairLen = matchCommonPunctuationPair(text, i)
            if (pairLen > 0) {
                segments.add(TextSegment(i, i + pairLen, SegmentKind.PUNCTUATION))
                i += pairLen
                continue
            }

            segments.add(TextSegment(i, i + charCount, SegmentKind.PUNCTUATION))
            i += charCount
        }
        return segments
    }

    private fun scoreSegment(text: String, seg: TextSegment, profile: FamilyProfile): Double {
        return when (seg.kind) {
            SegmentKind.CONTRACTION -> 1.0
            SegmentKind.LATIN_WORD -> scoreLatinWord(text, seg, profile)
            SegmentKind.DIGITS -> {
                val digits = seg.end - seg.start
                ceil(digits.toDouble() / profile.digitsPerToken).coerceAtLeast(1.0)
            }
            SegmentKind.CJK_HAN -> countCodePoints(text, seg.start, seg.end) * profile.cjkHanTokensPerChar
            SegmentKind.JAPANESE_KANA -> countCodePoints(text, seg.start, seg.end) * profile.kanaTokensPerChar
            SegmentKind.KOREAN_HANGUL -> countCodePoints(text, seg.start, seg.end) * profile.hangulTokensPerChar
            SegmentKind.CYRILLIC -> maxOf(1.0, countCodePoints(text, seg.start, seg.end) * profile.cyrillicTokensPerChar)
            SegmentKind.ARABIC -> maxOf(1.0, countCodePoints(text, seg.start, seg.end) * profile.arabicTokensPerChar)
            SegmentKind.OTHER_LETTER -> maxOf(1.0, countCodePoints(text, seg.start, seg.end) * profile.otherScriptTokensPerChar)
            SegmentKind.NEWLINE -> {
                val nlCount = countLineBreaks(text, seg.start, seg.end)
                ceil(nlCount / 2.0).coerceAtLeast(1.0)
            }
            SegmentKind.WHITESPACE -> {
                val wsLen = seg.end - seg.start
                if (wsLen <= 1) 1.0 else ceil(wsLen.toDouble() / profile.indentSpacesPerToken).coerceAtLeast(1.0)
            }
            SegmentKind.EMOJI -> scoreEmojiCluster(text, seg.start, seg.end, profile)
            SegmentKind.CJK_PUNCTUATION -> profile.cjkPunctTokensPerChar
            SegmentKind.PUNCTUATION -> 1.0
        }
    }

    private fun scoreLatinWord(text: String, seg: TextSegment, profile: FamilyProfile): Double {
        val wordStart = if (seg.hasLeadingSpace) seg.start + 1 else seg.start
        val wordEnd = seg.end
        val len = wordEnd - wordStart
        if (len <= 0) return 1.0

        // Split CamelCase identifiers (e.g. `getUserName` -> `get` + `User` + `Name`) for accurate code counts
        var subTokens = 0.0
        var runStart = wordStart
        var i = wordStart + 1
        while (i < wordEnd) {
            val prev = text[i - 1]
            val curr = text[i]
            val isCamelBoundary = prev.isLowerCase() && curr.isUpperCase()
            val isAcronymBoundary = i + 1 < wordEnd && prev.isUpperCase() && curr.isUpperCase() && text[i + 1].isLowerCase()
            if (isCamelBoundary || isAcronymBoundary) {
                subTokens += scoreLatinSubword(text, runStart, i, profile)
                runStart = i
            }
            i++
        }
        subTokens += scoreLatinSubword(text, runStart, wordEnd, profile)
        return maxOf(1.0, subTokens)
    }

    private fun scoreLatinSubword(text: String, start: Int, end: Int, profile: FamilyProfile): Double {
        val len = end - start
        if (len <= 0) return 0.0
        var nonAscii = 0
        var upperCount = 0
        for (i in start until end) {
            val ch = text[i]
            if (ch.code >= 128) nonAscii++
            if (ch.isUpperCase()) upperCount++
        }
        val allCapsPenalty = if (len >= 5 && upperCount == len) 1.25 else 1.0
        val diacriticCost = nonAscii * 0.45

        val base = when {
            len <= 6 -> 1.0
            len <= 10 -> 1.0 + (len - 6) * 0.22
            else -> 1.88 + (len - 10) / profile.latinSubwordSpan
        }
        return base * allCapsPenalty + diacriticCost
    }

    private fun scoreEmojiCluster(text: String, start: Int, end: Int, profile: FamilyProfile): Double {
        // Count primary emoji code points inside the cluster (ZWJ joins multiple emoji)
        var components = 0
        var i = start
        while (i < end) {
            val cp = Character.codePointAt(text, i)
            if (cp != 0x200D && cp != 0xFE0E && cp != 0xFE0F) {
                components++
            }
            i += Character.charCount(cp)
        }
        return maxOf(1, components) * profile.emojiTokensPerUnit
    }

    private fun trimKeepPrefix(text: String, maxTokens: Int, measure: (String) -> Int): String {
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            var mid = (lo + hi + 1) ushr 1
            if (mid < text.length && Character.isLowSurrogate(text[mid])) {
                if (mid - 1 > lo) {
                    mid--
                } else if (mid + 1 <= hi) {
                    mid++
                } else {
                    break
                }
            }
            if (mid <= lo) break
            if (measure(text.substring(0, mid)) <= maxTokens) {
                lo = mid
            } else {
                hi = mid - 1
                if (hi > lo && hi < text.length && Character.isLowSurrogate(text[hi])) {
                    hi--
                }
            }
        }
        return text.substring(0, lo)
    }

    private fun trimKeepSuffix(text: String, maxTokens: Int, measure: (String) -> Int): String {
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            var mid = (lo + hi) ushr 1
            if (mid < text.length && Character.isLowSurrogate(text[mid])) {
                if (mid + 1 < hi) {
                    mid++
                } else if (mid - 1 >= lo) {
                    mid--
                } else {
                    break
                }
            }
            if (measure(text.substring(mid)) <= maxTokens) {
                hi = mid
            } else {
                lo = mid + 1
                if (lo < hi && lo < text.length && Character.isLowSurrogate(text[lo])) {
                    lo++
                }
            }
        }
        return text.substring(hi)
    }

    private fun matchEnglishContraction(text: String, index: Int): Int {
        if (text[index] != '\'') return 0
        val remaining = text.length - index
        if (remaining >= 3) {
            val c1 = text[index + 1].lowercaseChar()
            val c2 = text[index + 2].lowercaseChar()
            val isTwoChar = (c1 == 'r' && c2 == 'e') || (c1 == 'v' && c2 == 'e') || (c1 == 'l' && c2 == 'l')
            if (isTwoChar && (remaining == 3 || !isLatinLetter(text[index + 3].code))) {
                return 3
            }
        }
        if (remaining >= 2) {
            val c1 = text[index + 1].lowercaseChar()
            val isOneChar = c1 == 's' || c1 == 't' || c1 == 'm' || c1 == 'd'
            if (isOneChar && (remaining == 2 || !isLatinLetter(text[index + 2].code))) {
                return 2
            }
        }
        return 0
    }

    private fun matchCommonPunctuationPair(text: String, index: Int): Int {
        if (index + 1 >= text.length) return 0
        val a = text[index]
        val b = text[index + 1]
        if (index + 2 < text.length && a == '.' && b == '.' && text[index + 2] == '.') {
            return 3
        }
        val isPair = when (a) {
            '.' -> b == '.'
            ':' -> b == ':' || b == ' ' || b == '"'
            ',' -> b == ' '
            '=' -> b == '=' || b == '>'
            '!' -> b == '='
            '<' -> b == '=' || b == '/' || b == '<'
            '>' -> b == '=' || b == '>'
            '-' -> b == '>' || b == '-'
            '/' -> b == '/' || b == '*' || b == '>'
            '*' -> b == '*' || b == '/'
            '{' -> b == '{'
            '}' -> b == '}'
            '"' -> b == ':' || b == ','
            else -> false
        }
        return if (isPair) 2 else 0
    }

    private fun scanSameLetterRun(text: String, start: Int, kind: SegmentKind): Int {
        val len = text.length
        var i = start
        while (i < len) {
            val cp = Character.codePointAt(text, i)
            if (classifyLetterKind(cp) != kind) break
            i += Character.charCount(cp)
        }
        return i
    }

    private fun scanEmojiCluster(text: String, start: Int): Int {
        val len = text.length
        var i = start + Character.charCount(Character.codePointAt(text, start))
        while (i < len) {
            val cp = Character.codePointAt(text, i)
            val step = Character.charCount(cp)
            when {
                cp == 0xFE0E || cp == 0xFE0F || cp in 0x1F3FB..0x1F3FF -> {
                    i += step
                }
                cp == 0x200D && i + step < len -> {
                    // ZWJ links to the next emoji component
                    i += step
                    val nextCp = Character.codePointAt(text, i)
                    i += Character.charCount(nextCp)
                }
                else -> break
            }
        }
        return i
    }

    private fun classifyLetterKind(cp: Int): SegmentKind? = when {
        isLatinLetter(cp) -> SegmentKind.LATIN_WORD
        isCjkHan(cp) -> SegmentKind.CJK_HAN
        isJapaneseKana(cp) -> SegmentKind.JAPANESE_KANA
        isKoreanHangul(cp) -> SegmentKind.KOREAN_HANGUL
        isCyrillic(cp) -> SegmentKind.CYRILLIC
        isArabic(cp) -> SegmentKind.ARABIC
        Character.isLetter(cp) -> SegmentKind.OTHER_LETTER
        else -> null
    }

    private fun isLatinLetter(cp: Int): Boolean =
        (cp in 'A'.code..'Z'.code) ||
            (cp in 'a'.code..'z'.code) ||
            (cp in 0x00C0..0x024F && cp != 0x00D7 && cp != 0x00F7)

    private fun isCjkHan(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF ||
            cp in 0x3400..0x4DBF ||
            cp in 0xF900..0xFAFF ||
            cp in 0x20000..0x2CEAF

    private fun isJapaneseKana(cp: Int): Boolean =
        cp in 0x3040..0x309F ||
            cp in 0x30A0..0x30FF ||
            cp in 0x31F0..0x31FF ||
            cp in 0xFF65..0xFF9F

    private fun isKoreanHangul(cp: Int): Boolean =
        cp in 0xAC00..0xD7AF ||
            cp in 0x1100..0x11FF ||
            cp in 0x3130..0x318F

    private fun isCyrillic(cp: Int): Boolean =
        cp in 0x0400..0x052F

    private fun isArabic(cp: Int): Boolean =
        cp in 0x0600..0x06FF || cp in 0x0750..0x077F || cp in 0x08A0..0x08FF

    private fun isCjkPunctuation(cp: Int): Boolean =
        cp in 0x3000..0x303F || cp in 0xFF01..0xFF60 || cp in 0xFFE0..0xFFEE

    private fun isEmojiStart(cp: Int): Boolean =
        cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x1F1E6..0x1F1FF

    private fun isAsciiDigit(cp: Int): Boolean = cp in '0'.code..'9'.code

    private fun isHorizontalSpace(cp: Int): Boolean =
        cp == ' '.code || cp == '\t'.code || cp == 0x00A0 || cp == 0x3000

    private fun countCodePoints(text: String, start: Int, end: Int): Int {
        var count = 0
        var i = start
        while (i < end) {
            i += Character.charCount(Character.codePointAt(text, i))
            count++
        }
        return count
    }

    private fun countLineBreaks(text: String, start: Int, end: Int): Int {
        var count = 0
        var i = start
        while (i < end) {
            if (text[i] == '\r' && i + 1 < end && text[i + 1] == '\n') {
                i += 2
            } else {
                i++
            }
            count++
        }
        return count
    }

    private fun utf8ByteLength(text: String): Int {
        var bytes = 0
        var i = 0
        val len = text.length
        while (i < len) {
            val cp = Character.codePointAt(text, i)
            bytes += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return bytes
    }
}
