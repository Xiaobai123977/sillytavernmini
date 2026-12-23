package com.stmini.core.storage.media

import com.stmini.core.model.ImageDimensions

object MediaHeaderProbe {
    const val MAX_PDF_BYTES = 64 * 1024 * 1024
    fun imageDimensions(b: ByteArray): ImageDimensions? {
        if (b.size < 10) return null
        fun u16(i: Int) = ((b[i].toInt() and 255) shl 8) or (b[i + 1].toInt() and 255)
        fun le16(i: Int) = (b[i].toInt() and 255) or ((b[i + 1].toInt() and 255) shl 8)
        fun u32(i: Int): Long = (0..3).fold(0L) { n, x -> (n shl 8) or (b[i + x].toLong() and 255) }
        fun pair(w: Long, h: Long): ImageDimensions? = if (w in 1..100_000 && h in 1..100_000) ImageDimensions(w.toInt(), h.toInt()) else null
        fun ascii(i: Int, s: String) = i + s.length <= b.size && s.indices.all { b[i + it].toInt() == s[it].code }
        if (b.size >= 24 && b.copyOfRange(0, 8).contentEquals(byteArrayOf(137.toByte(),80,78,71,13,10,26,10))) return pair(u32(16), u32(20))
        if (ascii(0,"GIF87a") || ascii(0,"GIF89a")) return pair(le16(6).toLong(), le16(8).toLong())
        if (ascii(0,"RIFF") && ascii(8,"WEBP") && b.size >= 30) when {
            ascii(12,"VP8 ") && b[23] == 0x9d.toByte() && b[24] == 1.toByte() && b[25] == 0x2a.toByte() -> return pair((le16(26) and 0x3fff).toLong(), (le16(28) and 0x3fff).toLong())
            ascii(12,"VP8L") && b.size >= 25 && b[20] == 0x2f.toByte() -> { val bits = (0..3).fold(0L) { n, x -> n or ((b[21+x].toLong() and 255) shl (8*x)) }; return pair((bits and 0x3fff)+1, ((bits shr 14) and 0x3fff)+1) }
            ascii(12,"VP8X") -> return pair((b[24].toLong() and 255)+((b[25].toLong() and 255) shl 8)+((b[26].toLong() and 255) shl 16)+1, (b[27].toLong() and 255)+((b[28].toLong() and 255) shl 8)+((b[29].toLong() and 255) shl 16)+1)
        }
        if (b[0] == 0xff.toByte() && b[1] == 0xd8.toByte()) {
            var i = 2
            while (i + 9 < b.size) {
                if (b[i] != 0xff.toByte()) { i++; continue }
                val marker = b[i+1].toInt() and 255
                if (marker == 0xff || marker == 1 || marker in 0xd0..0xd7) { i += 2; continue }
                if (marker in 0xc0..0xcf && marker !in setOf(0xc4,0xc8,0xcc)) return pair(u16(i+7).toLong(),u16(i+5).toLong())
                if (marker == 0xda) return null
                if (i+3 >= b.size) return null
                val len = u16(i+2); if (len < 2) return null; i += 2+len
            }
        }
        return null
    }
    fun isValidPdf(bytes: ByteArray): Boolean = bytes.isNotEmpty() && bytes.size <= MAX_PDF_BYTES && bytes.copyOfRange(0, minOf(1024,bytes.size)).toString(Charsets.ISO_8859_1).contains("%PDF-")
    fun magicMime(bytes: ByteArray): String? = when {
        bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
        bytes.size >= 8 && bytes.copyOfRange(0,8).contentEquals(byteArrayOf(137.toByte(),80,78,71,13,10,26,10)) -> "image/png"
        bytes.size >= 6 && (bytes.copyOfRange(0,6).toString(Charsets.US_ASCII) == "GIF87a" || bytes.copyOfRange(0,6).toString(Charsets.US_ASCII) == "GIF89a") -> "image/gif"
        bytes.size >= 12 && bytes.copyOfRange(0,4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8,12).toString(Charsets.US_ASCII) == "WEBP" -> "image/webp"
        else -> null
    }
}
