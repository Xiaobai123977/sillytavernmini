package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream
import java.util.zip.DeflaterOutputStream

class PngCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val chunks = parse(bytes)
        var chara: ByteArray? = null
        var ccv3: ByteArray? = null
        for (chunk in chunks) if (chunk.type == "tEXt" || chunk.type == "iTXt") {
            val text = textChunk(chunk.data) ?: continue
            val key = text.first.lowercase()
            val decoded = try { Base64.getDecoder().decode(text.second) } catch (_: Exception) { null } ?: continue
            if (key == "chara") chara = decoded
            if (key == "ccv3") ccv3 = decoded
        }
        val selected = ccv3 ?: chara ?: return validationError("missing_character_metadata")
        val doc = RawJsonDocument.fromJsonString(selected.toString(Charsets.UTF_8))
        val validation = CardValidator.validate(doc)
        val detected = validation.version ?: specVersion(doc.root)
        if (detected == null) validationError("invalid_card", validation.error ?: "invalid card")
        else DomainResult.Ok(DecodedCard(doc, selected, CardContainerFormat.PNG, detected, fileName, originalContainer = bytes.copyOf()))
    } catch (e: PngFormatException) { validationError(e.code, e.message ?: e.code) }
      catch (e: Exception) { validationError("invalid_png", e.message ?: "invalid PNG") }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = try {
        val original = card.originalContainer ?: return validationError("png_container_missing")
        val chunks = parse(original).filter { chunk ->
            if (chunk.type != "tEXt" && chunk.type != "iTXt") return@filter true
            val keyword = textChunk(chunk.data)?.first?.lowercase()
            keyword != "chara" && keyword != "ccv3"
        }.toMutableList()
        val encoded = Base64.getEncoder().encodeToString(jsonBytes(card))
        val metadata = mutableListOf<Chunk>()
        if (card.specVersion == CardSpecVersion.V3) metadata += Chunk("tEXt", textData("ccv3", encoded))
        metadata += Chunk("tEXt", textData("chara", encoded))
        val end = chunks.indexOfLast { it.type == "IEND" }
        if (end < 0) return validationError("png_missing_iend")
        chunks.addAll(end, metadata)
        DomainResult.Ok(write(chunks))
    } catch (e: Exception) { validationError("invalid_png", e.message ?: "invalid PNG") }

    private data class Chunk(val type: String, val data: ByteArray)
    private class PngFormatException(val code: String, message: String) : Exception(message)

    private fun parse(bytes: ByteArray): List<Chunk> {
        if (!isPng(bytes)) throw PngFormatException("invalid_png_signature", "invalid PNG signature")
        val result = mutableListOf<Chunk>(); var p = 8; var sawEnd = false
        while (p < bytes.size) {
            if (bytes.size - p < 12) throw PngFormatException("truncated_png_chunk", "truncated PNG chunk")
            val length = ByteBuffer.wrap(bytes, p, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > bytes.size - p - 12) throw PngFormatException("png_chunk_bounds", "PNG chunk exceeds input")
            val typeBytes = bytes.copyOfRange(p + 4, p + 8)
            val type = typeBytes.toString(Charsets.ISO_8859_1)
            val data = bytes.copyOfRange(p + 8, p + 8 + length)
            val expected = ByteBuffer.wrap(bytes, p + 8 + length, 4).order(ByteOrder.BIG_ENDIAN).int
            val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
            if (crc != expected) throw PngFormatException("png_crc_mismatch", "CRC mismatch in $type")
            result += Chunk(type, data); p += length + 12
            if (type == "IEND") { sawEnd = true; break }
        }
        if (!sawEnd || p != bytes.size) throw PngFormatException("invalid_png_structure", "invalid PNG structure")
        return result
    }

    private fun textChunk(data: ByteArray): Pair<String, String>? {
        val zero = data.indexOf(0); if (zero <= 0) return null
        if (data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1).length > 79) return null
        return when {
            data.size > zero + 3 && (data[zero + 1].toInt() == 0 || data[zero + 1].toInt() == 1) && data[zero + 2].toInt() == 0 -> {
                var p = zero + 3
                val langEnd = data.indexOfZero(p); if (langEnd < 0) return null; p = langEnd + 1
                val translatedEnd = data.indexOfZero(p); if (translatedEnd < 0) return null; p = translatedEnd + 1
                val payload = data.copyOfRange(p, data.size)
                val out = if (data[zero + 1].toInt() == 1) inflate(payload) else payload
                data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1) to out.toString(Charsets.UTF_8)
            }
            else -> data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1) to data.copyOfRange(zero + 1, data.size).toString(Charsets.ISO_8859_1)
        }
    }
    private fun ByteArray.indexOfZero(start: Int): Int { for (i in start until size) if (this[i].toInt() == 0) return i; return -1 }
    private fun inflate(data: ByteArray): ByteArray = InflaterInputStream(data.inputStream()).readBytes()
    private fun textData(key: String, value: String): ByteArray = (key + "\u0000" + value).toByteArray(Charsets.ISO_8859_1)
    private fun write(chunks: List<Chunk>): ByteArray {
        val out = ByteArrayOutputStream(); out.write(SIGNATURE)
        for (c in chunks) { val type = c.type.toByteArray(Charsets.ISO_8859_1); val len = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(c.data.size).array(); out.write(len); out.write(type); out.write(c.data); out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(CRC32().apply { update(type); update(c.data) }.value.toInt()).array()) }
        return out.toByteArray()
    }
    companion object {
        private val SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        fun isPng(bytes: ByteArray): Boolean = bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(SIGNATURE)
    }
}
