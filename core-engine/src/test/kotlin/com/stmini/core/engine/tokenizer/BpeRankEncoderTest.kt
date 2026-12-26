package com.stmini.core.engine.tokenizer

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BpeRankEncoderTest {

    private fun buildTiktokenTable(entries: List<Pair<ByteArray, Int>>): String =
        entries.joinToString("\n") { (bytes, rank) ->
            "${BpeRankEncoder.encodeBase64(bytes)} $rank"
        }

    @Test
    fun `parses tiktoken table and executes exact minimum-rank BPE merge order`() {
        // Explicit raw .tiktoken lines: a=0, b=1, c=2, d=3, bc=4, ab=5, abc=6
        // Because rank("bc")=4 < rank("ab")=5, "abcd" MUST merge "bc" first -> ("a"+"bc")="abc" -> ["abc", "d"] = [6, 3]
        val table = """
            YQ== 0
            Yg== 1
            Yw== 2
            ZA== 3
            YmM= 4
            YWI= 5
            YWJj 6
        """.trimIndent()

        val encoder = BpeRankEncoder.parseTiktoken(table)
        assertEquals(7, encoder.vocabSize)

        val encoded = encoder.encode("abcd")
        assertArrayEquals(intArrayOf(6, 3), encoded)
        assertEquals(2, encoder.countTokens("abcd"))
        assertEquals("abcd", encoder.decode(encoded))
        assertEquals(listOf("abc", "d"), encoder.decodeChunks(encoded))
    }

    @Test
    fun `breaks equal-rank ties leftmost first and matches textbook aaabdaaabac merges`() {
        val entries = listOf(
            "a".toByteArray() to 0,
            "b".toByteArray() to 1,
            "c".toByteArray() to 2,
            "d".toByteArray() to 3,
            "aa".toByteArray() to 4,
            "ab".toByteArray() to 5,
            "aaab".toByteArray() to 6,
        )
        val encoder = BpeRankEncoder.parseTiktoken(buildTiktokenTable(entries))

        // "aaa" has two adjacent "aa" pairs with identical rank 4 -> leftmost wins: ["aa", "a"] = [4, 0]
        assertArrayEquals(intArrayOf(4, 0), encoder.encode("aaa"))
        assertEquals("aaa", encoder.decode(intArrayOf(4, 0)))

        // "aaabdaaabac" -> ["aaab", "d", "aaab", "a", "c"] = [6, 3, 6, 0, 2]
        val tokens = encoder.encode("aaabdaaabac")
        assertArrayEquals(intArrayOf(6, 3, 6, 0, 2), tokens)
        assertEquals("aaabdaaabac", encoder.decode(tokens))
    }

    @Test
    fun `round-trips multi-byte UTF-8 Chinese and Emoji split across individual byte tokens`() {
        // Register all 256 raw single bytes (0..255) plus BPE merge chain leading to UTF-8 token "你好"
        val entries = ArrayList<Pair<ByteArray, Int>>(261)
        for (b in 0..255) {
            entries.add(byteArrayOf(b.toByte()) to b)
        }
        val niBytes = "你".toByteArray(Charsets.UTF_8)
        val haoBytes = "好".toByteArray(Charsets.UTF_8)
        val niHaoBytes = "你好".toByteArray(Charsets.UTF_8)
        entries.add(niBytes.copyOfRange(0, 2) to 256)
        entries.add(niBytes to 257)
        entries.add(haoBytes.copyOfRange(0, 2) to 258)
        entries.add(haoBytes to 259)
        entries.add(niHaoBytes to 260)

        val encoder = BpeRankEncoder.parseTiktoken(buildTiktokenTable(entries), preTokenize = false)

        val sample = "你好世界🚀✨!"
        val tokens = encoder.encode(sample)
        // "你好" is 1 token (260), "世界" is 6 UTF-8 bytes, "🚀" is 4 bytes, "✨" is 3 bytes, "!" is 1 byte -> 1 + 6 + 4 + 3 + 1 = 15
        assertEquals(15, tokens.size)
        assertEquals(260, tokens[0])
        assertEquals(sample, encoder.decode(tokens))

        // decodeChunks must coalesce split multi-byte UTF-8 sequences cleanly so joining reproduces original text
        val chunks = encoder.decodeChunks(tokens)
        assertEquals(sample, chunks.joinToString(""))
        assertEquals("你好", chunks[0])
    }

    @Test
    fun `supports special tokens when enabled and encodes them literally when disabled`() {
        val entries = ArrayList<Pair<ByteArray, Int>>(256)
        for (b in 0..255) {
            entries.add(byteArrayOf(b.toByte()) to b)
        }
        val specials = mapOf("<|im_start|>" to 500, "<|im_end|>" to 501)
        val encoder = BpeRankEncoder.parseTiktoken(buildTiktokenTable(entries), specialTokens = specials)

        val text = "<|im_start|>hi<|im_end|>"
        val withSpecial = encoder.encode(text, allowSpecialTokens = true)
        assertArrayEquals(intArrayOf(500, 'h'.code, 'i'.code, 501), withSpecial)
        assertEquals(text, encoder.decode(withSpecial))
        assertEquals(listOf("<|im_start|>", "h", "i", "<|im_end|>"), encoder.decodeChunks(withSpecial))

        // When allowSpecialTokens is false, special token syntax is encoded as ordinary bytes
        val ordinary = encoder.encode(text, allowSpecialTokens = false)
        assertEquals(text.length, ordinary.size)
        assertEquals(text, encoder.decode(ordinary))
    }

    @Test
    fun `handles empty text, partial vocab fallback bytes, and very long unspaced input safely`() {
        val encoder = BpeRankEncoder.parseTiktoken("YQ== 0\nYWE= 1")
        assertArrayEquals(IntArray(0), encoder.encode(""))
        assertEquals(0, encoder.countTokens(""))
        assertEquals("", encoder.decode(IntArray(0)))

        // Unseen characters in a partial table still encode/decode losslessly without crashing
        val mixed = "aa!?"
        val encoded = encoder.encode(mixed)
        assertEquals(3, encoded.size) // "aa" + "!" + "?"
        assertEquals(mixed, encoder.decode(encoded))

        // Very long single unspaced run (> 4096 bytes) is chunked cleanly without quadratic stall
        val huge = "a".repeat(20_000)
        val hugeTokens = encoder.encode(huge)
        assertEquals(10_000, hugeTokens.size)
        assertEquals(huge, encoder.decode(hugeTokens))
    }

    @Test
    fun `rejects malformed tiktoken tables cleanly`() {
        // Empty table
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("   \n  ") }
        // Missing rank
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ==") }
        // Extra columns
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ== 0 extra") }
        // Non-numeric rank
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ== abc") }
        // Negative rank
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ== -5") }
        // Invalid Base64 length / chars / padding
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ= 0") }
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("@@@= 0") }
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("==== 0") }
        // Duplicate token bytes
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ== 0\nYQ== 1") }
        // Duplicate rank
        assertThrows(IllegalArgumentException::class.java) { BpeRankEncoder.parseTiktoken("YQ== 0\nYg== 0") }
        // Special token colliding with mergeable rank
        assertThrows(IllegalArgumentException::class.java) {
            BpeRankEncoder.parseTiktoken("YQ== 0", specialTokens = mapOf("<|end|>" to 0))
        }

        // Lenient helper returns null on malformed input
        assertNull(BpeRankEncoder.parseTiktokenOrNull("invalid_line"))
        assertTrue(BpeRankEncoder.parseTiktokenOrNull("YQ== 0") != null)
    }
}
