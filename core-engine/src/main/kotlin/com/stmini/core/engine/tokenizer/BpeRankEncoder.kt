package com.stmini.core.engine.tokenizer

/**
 * Zero-dependency Byte-Level BPE encoder/decoder compatible with OpenAI `.tiktoken` rank tables.
 *
 * Implements the standard tiktoken algorithm:
 * 1. Parses `<base64_bytes> <rank>` `.tiktoken` vocabulary tables using an internal RFC 4648 decoder.
 * 2. Splits ordinary text into pre-tokenized pieces (or optionally encodes raw UTF-8 streams).
 * 3. Runs iterative lowest-rank byte-pair merges within each piece.
 * 4. Supports lossless `decode` / `decodeChunks` and optional special token matching.
 *
 * Designed as an opt-in runtime loader so the APK never bundles multi-megabyte vocabulary files.
 */
class BpeRankEncoder private constructor(
    private val encoder: Map<ByteKey, Int>,
    private val decoder: Map<Int, ByteArray>,
    private val specialTokens: Map<String, Int>,
    private val specialDecoder: Map<Int, String>,
    private val maxRank: Int,
    private val preTokenize: Boolean,
) {
    /** Total number of mergeable byte tokens in this table. */
    val vocabSize: Int get() = encoder.size

    /** Total number of registered special tokens. */
    val specialTokenCount: Int get() = specialTokens.size

    /**
     * Encodes [text] into BPE token IDs.
     *
     * When [allowSpecialTokens] is true and [specialTokens] is non-empty, literal occurrences
     * of registered special tokens are matched greedily (longest match first) and emitted with
     * their configured IDs.
     */
    fun encode(text: String, allowSpecialTokens: Boolean = false): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val out = IntArrayBuilder(maxOf(16, text.length / 2))
        if (!allowSpecialTokens || specialTokens.isEmpty()) {
            encodeOrdinaryInto(text, out)
        } else {
            encodeWithSpecialInto(text, out)
        }
        return out.toIntArray()
    }

    /** Counts the exact number of BPE tokens produced for [text]. */
    fun countTokens(text: String, allowSpecialTokens: Boolean = false): Int {
        if (text.isEmpty()) return 0
        return encode(text, allowSpecialTokens).size
    }

    /** Decodes a sequence of BPE token IDs back into a UTF-8 string. */
    fun decode(tokens: IntArray): String {
        if (tokens.isEmpty()) return ""
        val sb = StringBuilder(tokens.size * 3)
        val byteBuf = ByteArrayBuilder(tokens.size * 3)

        fun flushBytes() {
            if (byteBuf.size > 0) {
                sb.append(byteBuf.toUtf8String())
                byteBuf.clear()
            }
        }

        for (id in tokens) {
            val special = specialDecoder[id]
            if (special != null) {
                flushBytes()
                sb.append(special)
                continue
            }
            val bytes = decoder[id]
            if (bytes != null) {
                byteBuf.append(bytes)
                continue
            }
            val fallbackByte = decodeFallbackByte(id)
            if (fallbackByte >= 0) {
                byteBuf.appendByte(fallbackByte.toByte())
            }
        }
        flushBytes()
        return sb.toString()
    }

    /** List overload of [decode]. */
    fun decode(tokens: List<Int>): String {
        if (tokens.isEmpty()) return ""
        val arr = IntArray(tokens.size) { tokens[it] }
        return decode(arr)
    }

    /**
     * Decodes [tokens] into human-readable string chunks, grouping multi-token UTF-8 byte
     * sequences when necessary so joining the chunks reproduces [decode].
     */
    fun decodeChunks(tokens: IntArray): List<String> {
        if (tokens.isEmpty()) return emptyList()
        val chunks = ArrayList<String>(tokens.size)
        val pending = ByteArrayBuilder(16)

        fun flushPending() {
            if (pending.size > 0) {
                chunks.add(pending.toUtf8String())
                pending.clear()
            }
        }

        for (id in tokens) {
            val special = specialDecoder[id]
            if (special != null) {
                flushPending()
                chunks.add(special)
                continue
            }
            val bytes = decoder[id] ?: decodeFallbackByte(id).takeIf { it >= 0 }?.let { byteArrayOf(it.toByte()) }
            if (bytes == null || bytes.isEmpty()) continue
            pending.append(bytes)
            if (pending.isCompleteUtf8()) {
                flushPending()
            }
        }
        flushPending()
        return chunks
    }

    private fun encodeWithSpecialInto(text: String, out: IntArrayBuilder) {
        val sortedSpecials = specialTokens.keys.sortedByDescending { it.length }
        var ordinaryStart = 0
        var i = 0
        val len = text.length
        while (i < len) {
            var matched: String? = null
            for (token in sortedSpecials) {
                if (text.startsWith(token, i)) {
                    matched = token
                    break
                }
            }
            if (matched != null) {
                if (i > ordinaryStart) {
                    encodeOrdinaryInto(text.substring(ordinaryStart, i), out)
                }
                out.add(specialTokens.getValue(matched))
                i += matched.length
                ordinaryStart = i
            } else {
                i++
            }
        }
        if (ordinaryStart < len) {
            encodeOrdinaryInto(text.substring(ordinaryStart), out)
        }
    }

    private fun encodeOrdinaryInto(text: String, out: IntArrayBuilder) {
        if (!preTokenize) {
            encodeByteChunks(text.toByteArray(Charsets.UTF_8), out)
            return
        }
        val pieces = SubwordTokenizer.preTokenize(text)
        for (piece in pieces) {
            val slice = text.substring(piece.start, piece.end)
            val bytes = slice.toByteArray(Charsets.UTF_8)
            encodeByteChunks(bytes, out)
        }
    }

    private fun encodeByteChunks(bytes: ByteArray, out: IntArrayBuilder) {
        if (bytes.isEmpty()) return
        if (bytes.size <= MAX_BPE_PIECE_BYTES) {
            encodePieceBytes(bytes, 0, bytes.size, out)
            return
        }
        // Guard against pathological O(n^2) blowup on gigantic unspaced blobs (e.g., 100KB base64).
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + MAX_BPE_PIECE_BYTES, bytes.size)
            encodePieceBytes(bytes, offset, end, out)
            offset = end
        }
    }

    private fun encodePieceBytes(bytes: ByteArray, start: Int, end: Int, out: IntArrayBuilder) {
        val length = end - start
        if (length <= 0) return

        // Fast path: whole piece already exists in mergeable ranks
        val fullRank = lookupRank(bytes, start, end)
        if (fullRank != NO_RANK) {
            out.add(fullRank)
            return
        }
        if (length == 1) {
            out.add(fallbackByteId(bytes[start]))
            return
        }

        // Standard tiktoken byte_pair_merge:
        // partsStart[i] is byte offset of token i; partsRank[i] is rank of merging parts i and i+1.
        val countInit = length + 1
        val partsStart = IntArray(countInit) { start + it }
        val partsRank = IntArray(countInit) { Int.MAX_VALUE }
        var partCount = countInit

        for (i in 0 until partCount - 2) {
            partsRank[i] = lookupRankOrMax(bytes, partsStart[i], partsStart[i + 2])
        }

        while (partCount > 2) {
            var minRank = Int.MAX_VALUE
            var minIdx = -1
            val mergeLimit = partCount - 2
            for (i in 0 until mergeLimit) {
                val r = partsRank[i]
                if (r < minRank) {
                    minRank = r
                    minIdx = i
                }
            }
            if (minIdx < 0 || minRank == Int.MAX_VALUE) {
                break
            }

            // Remove boundary at (minIdx + 1) by shifting left
            val removeIdx = minIdx + 1
            System.arraycopy(partsStart, removeIdx + 1, partsStart, removeIdx, partCount - removeIdx - 1)
            System.arraycopy(partsRank, removeIdx + 1, partsRank, removeIdx, partCount - removeIdx - 1)
            partCount--

            // Recompute merge ranks for affected neighbors (minIdx and minIdx - 1)
            partsRank[minIdx] = if (minIdx + 2 < partCount) {
                lookupRankOrMax(bytes, partsStart[minIdx], partsStart[minIdx + 2])
            } else {
                Int.MAX_VALUE
            }
            if (minIdx > 0) {
                partsRank[minIdx - 1] = if (minIdx + 1 < partCount) {
                    lookupRankOrMax(bytes, partsStart[minIdx - 1], partsStart[minIdx + 1])
                } else {
                    Int.MAX_VALUE
                }
            }
        }

        val tokenCount = partCount - 1
        for (i in 0 until tokenCount) {
            val s = partsStart[i]
            val e = partsStart[i + 1]
            val rank = lookupRank(bytes, s, e)
            if (rank != NO_RANK) {
                out.add(rank)
            } else {
                // Partial test vocabulary fallback: emit lossless single-byte fallback IDs
                for (bIdx in s until e) {
                    val singleRank = lookupRank(bytes, bIdx, bIdx + 1)
                    out.add(if (singleRank != NO_RANK) singleRank else fallbackByteId(bytes[bIdx]))
                }
            }
        }
    }

    private fun lookupRank(bytes: ByteArray, start: Int, end: Int): Int {
        return encoder[ByteKey.slice(bytes, start, end)] ?: NO_RANK
    }

    private fun lookupRankOrMax(bytes: ByteArray, start: Int, end: Int): Int {
        return encoder[ByteKey.slice(bytes, start, end)] ?: Int.MAX_VALUE
    }

    private fun fallbackByteId(b: Byte): Int = maxRank + 1 + (b.toInt() and 0xFF)

    private fun decodeFallbackByte(id: Int): Int {
        val offset = id - (maxRank + 1)
        return if (offset in 0..255) offset else -1
    }

    /** Value-equality byte slice key allowing zero-copy lookups into the BPE rank map. */
    private class ByteKey(
        private val bytes: ByteArray,
        private val start: Int,
        private val end: Int,
        private val hash: Int,
    ) {
        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ByteKey) return false
            val len = end - start
            if (len != other.end - other.start) return false
            for (i in 0 until len) {
                if (bytes[start + i] != other.bytes[other.start + i]) return false
            }
            return true
        }

        companion object {
            fun own(copy: ByteArray): ByteKey = slice(copy, 0, copy.size)

            fun slice(bytes: ByteArray, start: Int, end: Int): ByteKey {
                var h = 1
                for (i in start until end) {
                    h = 31 * h + bytes[i]
                }
                return ByteKey(bytes, start, end, h)
            }
        }
    }

    private class IntArrayBuilder(initialCapacity: Int) {
        private var data = IntArray(maxOf(8, initialCapacity))
        var size: Int = 0
            private set

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        fun toIntArray(): IntArray = data.copyOf(size)
    }

    private class ByteArrayBuilder(initialCapacity: Int) {
        private var data = ByteArray(maxOf(16, initialCapacity))
        var size: Int = 0
            private set

        fun append(bytes: ByteArray) {
            ensureCapacity(size + bytes.size)
            System.arraycopy(bytes, 0, data, size, bytes.size)
            size += bytes.size
        }

        fun appendByte(b: Byte) {
            ensureCapacity(size + 1)
            data[size++] = b
        }

        fun clear() {
            size = 0
        }

        fun toUtf8String(): String = String(data, 0, size, Charsets.UTF_8)

        /** Checks whether buffered bytes end on a complete UTF-8 scalar boundary. */
        fun isCompleteUtf8(): Boolean {
            var i = 0
            while (i < size) {
                val b0 = data[i].toInt() and 0xFF
                val expectedLen = when {
                    b0 and 0x80 == 0 -> 1
                    b0 and 0xE0 == 0xC0 -> 2
                    b0 and 0xF0 == 0xE0 -> 3
                    b0 and 0xF8 == 0xF0 -> 4
                    else -> return true // Invalid lead byte: flush immediately
                }
                if (i + expectedLen > size) return false
                for (k in 1 until expectedLen) {
                    if ((data[i + k].toInt() and 0xC0) != 0x80) return true
                }
                i += expectedLen
            }
            return true
        }

        private fun ensureCapacity(needed: Int) {
            if (needed <= data.size) return
            var next = data.size * 2
            while (next < needed) next *= 2
            data = data.copyOf(next)
        }
    }

    companion object {
        private const val NO_RANK = -1
        private const val MAX_BPE_PIECE_BYTES = 4096

        /**
         * Parses a standard `.tiktoken` vocabulary table where each non-blank line contains
         * `<base64_token_bytes> <non_negative_integer_rank>`.
         *
         * @throws IllegalArgumentException if the table is empty or any line is malformed.
         */
        fun parseTiktoken(
            tableText: String,
            specialTokens: Map<String, Int> = emptyMap(),
            preTokenize: Boolean = true,
        ): BpeRankEncoder {
            val encoderMap = LinkedHashMap<ByteKey, Int>()
            val decoderMap = LinkedHashMap<Int, ByteArray>()
            var maxRank = -1
            var lineNumber = 0

            for (rawLine in tableText.lineSequence()) {
                lineNumber++
                val line = rawLine.trim()
                if (line.isEmpty()) continue

                val firstSpace = line.indexOf(' ')
                if (firstSpace <= 0 || firstSpace == line.lastIndex) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: expected '<base64> <rank>'")
                }
                val tokenB64 = line.substring(0, firstSpace)
                val rankPart = line.substring(firstSpace + 1).trim()
                if (rankPart.indexOf(' ') >= 0) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: unexpected extra columns")
                }
                val rank = rankPart.toIntOrNull()
                    ?: throw IllegalArgumentException("Malformed tiktoken line $lineNumber: invalid rank '$rankPart'")
                if (rank < 0) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: negative rank $rank")
                }

                val bytes = try {
                    decodeBase64(tokenB64)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: ${e.message}", e)
                }
                if (bytes.isEmpty()) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: empty token bytes")
                }

                val key = ByteKey.own(bytes)
                if (encoderMap.putIfAbsent(key, rank) != null) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: duplicate token bytes")
                }
                if (decoderMap.putIfAbsent(rank, bytes) != null) {
                    throw IllegalArgumentException("Malformed tiktoken line $lineNumber: duplicate rank $rank")
                }
                if (rank > maxRank) maxRank = rank
            }

            if (encoderMap.isEmpty()) {
                throw IllegalArgumentException("Tiktoken vocabulary table is empty")
            }

            return buildChecked(encoderMap, decoderMap, specialTokens, maxRank, preTokenize)
        }

        /** Lenient wrapper around [parseTiktoken] returning `null` if [tableText] is malformed. */
        fun parseTiktokenOrNull(
            tableText: String,
            specialTokens: Map<String, Int> = emptyMap(),
            preTokenize: Boolean = true,
        ): BpeRankEncoder? = runCatching {
            parseTiktoken(tableText, specialTokens, preTokenize)
        }.getOrNull()

        /** Builds a [BpeRankEncoder] directly from raw byte-to-rank mappings. */
        fun fromRanks(
            mergeableRanks: Map<ByteArray, Int>,
            specialTokens: Map<String, Int> = emptyMap(),
            preTokenize: Boolean = true,
        ): BpeRankEncoder {
            require(mergeableRanks.isNotEmpty()) { "Mergeable ranks map must not be empty" }
            val encoderMap = LinkedHashMap<ByteKey, Int>(mergeableRanks.size)
            val decoderMap = LinkedHashMap<Int, ByteArray>(mergeableRanks.size)
            var maxRank = -1
            for ((rawBytes, rank) in mergeableRanks) {
                require(rawBytes.isNotEmpty()) { "Token byte sequence must not be empty" }
                require(rank >= 0) { "Token rank must be non-negative: $rank" }
                val copy = rawBytes.copyOf()
                val key = ByteKey.own(copy)
                require(encoderMap.putIfAbsent(key, rank) == null) { "Duplicate token bytes for rank $rank" }
                require(decoderMap.putIfAbsent(rank, copy) == null) { "Duplicate rank $rank" }
                if (rank > maxRank) maxRank = rank
            }
            return buildChecked(encoderMap, decoderMap, specialTokens, maxRank, preTokenize)
        }

        private fun buildChecked(
            encoderMap: Map<ByteKey, Int>,
            decoderMap: Map<Int, ByteArray>,
            specialTokens: Map<String, Int>,
            initialMaxRank: Int,
            preTokenize: Boolean,
        ): BpeRankEncoder {
            var maxRank = initialMaxRank
            val specialCopy = LinkedHashMap<String, Int>(specialTokens.size)
            val specialDec = LinkedHashMap<Int, String>(specialTokens.size)
            for ((token, id) in specialTokens) {
                require(token.isNotEmpty()) { "Special token string must not be empty" }
                require(id >= 0) { "Special token id must be non-negative: $id" }
                require(id !in decoderMap) { "Special token id $id collides with mergeable rank" }
                require(specialDec.putIfAbsent(id, token) == null) { "Duplicate special token id $id" }
                specialCopy[token] = id
                if (id > maxRank) maxRank = id
            }
            return BpeRankEncoder(
                encoder = encoderMap,
                decoder = decoderMap,
                specialTokens = specialCopy,
                specialDecoder = specialDec,
                maxRank = maxRank,
                preTokenize = preTokenize,
            )
        }

        private val BASE64_DECODE = IntArray(128) { -1 }.apply {
            for (c in 'A'..'Z') this[c.code] = c.code - 'A'.code
            for (c in 'a'..'z') this[c.code] = 26 + (c.code - 'a'.code)
            for (c in '0'..'9') this[c.code] = 52 + (c.code - '0'.code)
            this['+'.code] = 62
            this['/'.code] = 63
        }

        private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        /** Pure-Kotlin RFC 4648 Base64 decoder (works identically across all JVM / Android API levels). */
        internal fun decodeBase64(input: String): ByteArray {
            val len = input.length
            if (len == 0 || len % 4 != 0) {
                throw IllegalArgumentException("Invalid Base64 length: $len")
            }
            val padCount = when {
                input[len - 1] == '=' && input[len - 2] == '=' -> 2
                input[len - 1] == '=' -> 1
                else -> 0
            }
            val outLen = (len / 4) * 3 - padCount
            if (outLen <= 0) {
                throw IllegalArgumentException("Invalid Base64 padding")
            }
            val out = ByteArray(outLen)
            var outIdx = 0
            var i = 0
            while (i < len) {
                val isLastGroup = (i + 4 == len)
                val c0 = decodeB64Char(input[i])
                val c1 = decodeB64Char(input[i + 1])
                val ch2 = input[i + 2]
                val ch3 = input[i + 3]

                val c2 = if (isLastGroup && padCount == 2) {
                    if (ch2 != '=') throw IllegalArgumentException("Invalid Base64 padding")
                    0
                } else {
                    decodeB64Char(ch2)
                }
                val c3 = if (isLastGroup && padCount >= 1) {
                    if (ch3 != '=') throw IllegalArgumentException("Invalid Base64 padding")
                    0
                } else {
                    decodeB64Char(ch3)
                }

                val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
                out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
                if (outIdx < outLen) out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
                if (outIdx < outLen) out[outIdx++] = (triple and 0xFF).toByte()
                i += 4
            }
            return out
        }

        /** Pure-Kotlin RFC 4648 Base64 encoder (useful for generating `.tiktoken` tables). */
        internal fun encodeBase64(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
            var i = 0
            while (i < bytes.size) {
                val b0 = bytes[i].toInt() and 0xFF
                val has1 = i + 1 < bytes.size
                val has2 = i + 2 < bytes.size
                val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
                val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                sb.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
                sb.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
                sb.append(if (has1) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
                sb.append(if (has2) BASE64_ALPHABET[triple and 0x3F] else '=')
                i += 3
            }
            return sb.toString()
        }

        private fun decodeB64Char(ch: Char): Int {
            val code = ch.code
            if (code >= 128) throw IllegalArgumentException("Invalid Base64 character '$ch'")
            val value = BASE64_DECODE[code]
            if (value < 0) throw IllegalArgumentException("Invalid Base64 character '$ch'")
            return value
        }
    }
}
