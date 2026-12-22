package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

class PngCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val chunks = parse(bytes)
        val selectedText = firstMatchingTextChunk(chunks, "ccv3")
            ?: firstMatchingTextChunk(chunks, "chara")
            ?: return validationError("missing_character_metadata")
        val selected = decodeCandidate(selectedText)
        DomainResult.Ok(
            DecodedCard(
                selected.document,
                selected.bytes,
                CardContainerFormat.PNG,
                selected.version,
                fileName,
                originalContainer = bytes.copyOf(),
            ),
        )
    } catch (e: PngFormatException) {
        validationError(e.code, e.message ?: e.code)
    } catch (e: Exception) {
        validationError("invalid_png", e.message ?: "invalid PNG")
    }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = try {
        val original = card.originalContainer ?: return validationError("png_container_missing")
        val chunks = parse(original).filter { chunk ->
            if (chunk.type != "tEXt" && chunk.type != "iTXt") return@filter true
            val keyword = textChunk(chunk.type, chunk.data)?.first?.lowercase()
            keyword != "chara" && keyword != "ccv3"
        }.toMutableList()
        val json = jsonBytes(card).toString(Charsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        val metadata = mutableListOf<Chunk>()
        val v2 = if (card.specVersion == CardSpecVersion.V2) convertedV3(json) else null
        if (v2 != null) metadata += Chunk("tEXt", textData("ccv3", Base64.getEncoder().encodeToString(v2.toByteArray(Charsets.UTF_8))))
        else if (card.specVersion == CardSpecVersion.V3) metadata += Chunk("tEXt", textData("ccv3", encoded))
        metadata += Chunk("tEXt", textData("chara", encoded))
        val end = chunks.indexOfLast { it.type == "IEND" }
        if (end < 0) return validationError("png_missing_iend")
        chunks.addAll(end, metadata)
        DomainResult.Ok(write(chunks))
    } catch (e: PngFormatException) {
        validationError(e.code, e.message ?: e.code)
    } catch (e: Exception) {
        validationError("invalid_png", e.message ?: "invalid PNG")
    }

    private fun convertedV3(json: String): String? = runCatching {
        val root = Json.parseToJsonElement(json) as? kotlinx.serialization.json.JsonObject ?: return null
        JsonObject(root.toMutableMap().also {
            it["spec"] = JsonPrimitive("chara_card_v3")
            it["spec_version"] = JsonPrimitive("3.0")
        }).toString()
    }.getOrNull()

    private fun firstMatchingTextChunk(chunks: List<Chunk>, keyword: String): Pair<String, String>? {
        for (chunk in chunks) {
            if (chunk.type != "tEXt" && chunk.type != "iTXt") continue
            val zero = chunk.data.indexOf(0)
            if (zero <= 0 || zero > 79) continue
            val chunkKeyword = chunk.data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1)
            if (!chunkKeyword.equals(keyword, ignoreCase = true)) continue
            return textChunk(chunk.type, chunk.data)
                ?: throw PngFormatException("invalid_png_text_chunk", "Invalid $chunkKeyword metadata chunk")
        }
        return null
    }

    private fun decodeCandidate(text: Pair<String, String>): Candidate {
        val decoded = Base64.getDecoder().decode(text.second)
        val document = RawJsonDocument.fromJsonString(decoded.toString(Charsets.UTF_8))
        val validation = CardValidator.validate(document)
        val version = validation.version ?: throw IllegalArgumentException(validation.error ?: "invalid card")
        return Candidate(document, decoded, version)
    }

    private data class Candidate(val document: RawJsonDocument, val bytes: ByteArray, val version: CardSpecVersion)
    private data class Chunk(val type: String, val data: ByteArray)
    private class PngFormatException(val code: String, message: String) : Exception(message)

    private fun parse(bytes: ByteArray): List<Chunk> {
        if (!isPng(bytes)) throw PngFormatException("invalid_png_signature", "invalid PNG signature")
        val result = mutableListOf<Chunk>()
        var position = 8
        var sawEnd = false
        while (position < bytes.size) {
            if (bytes.size - position < 12) throw PngFormatException("truncated_png_chunk", "truncated PNG chunk")
            val length = ByteBuffer.wrap(bytes, position, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > bytes.size - position - 12) throw PngFormatException("png_chunk_bounds", "PNG chunk exceeds input")
            val typeBytes = bytes.copyOfRange(position + 4, position + 8)
            val type = typeBytes.toString(Charsets.ISO_8859_1)
            val data = bytes.copyOfRange(position + 8, position + 8 + length)
            val expected = ByteBuffer.wrap(bytes, position + 8 + length, 4).order(ByteOrder.BIG_ENDIAN).int
            val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
            if (crc != expected) throw PngFormatException("png_crc_mismatch", "CRC mismatch in $type")
            result += Chunk(type, data)
            position += length + 12
            if (type == "IEND") {
                sawEnd = true
                break
            }
        }
        if (!sawEnd || position != bytes.size) throw PngFormatException("invalid_png_structure", "invalid PNG structure")
        return result
    }

    private fun textChunk(type: String, data: ByteArray): Pair<String, String>? {
        val zero = data.indexOf(0)
        if (zero <= 0) return null
        if (data.copyOfRange(0, zero).size > 79) return null
        val key = data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1)
        if (type == "tEXt") {
            return key to data.copyOfRange(zero + 1, data.size).toString(Charsets.ISO_8859_1)
        }
        if (type != "iTXt" || data.size <= zero + 2) return null
        val compressed = data[zero + 1].toInt() and 0xff
        val compressionMethod = data[zero + 2].toInt() and 0xff
        if (compressed !in 0..1 || compressionMethod != 0) return null
        var position = zero + 3
        val languageEnd = data.indexOfZero(position)
        if (languageEnd < 0) return null
        position = languageEnd + 1
        val translatedEnd = data.indexOfZero(position)
        if (translatedEnd < 0) return null
        position = translatedEnd + 1
        val payload = data.copyOfRange(position, data.size)
        val text = if (compressed == 1) inflate(payload) else payload
        return key to text.toString(Charsets.UTF_8)
    }

    private fun ByteArray.indexOfZero(start: Int): Int {
        for (index in start until size) if (this[index].toInt() == 0) return index
        return -1
    }

    private fun inflate(data: ByteArray): ByteArray {
        val inflater = Inflater()
        inflater.setInput(data)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            while (!inflater.finished()) {
                val count = try {
                    inflater.inflate(buffer)
                } catch (_: DataFormatException) {
                    throw PngFormatException("invalid_itxt_compression", "invalid iTXt zlib stream")
                }
                if (count == 0) {
                    if (inflater.needsDictionary() || inflater.needsInput()) {
                        throw PngFormatException("invalid_itxt_compression", "incomplete iTXt zlib stream")
                    }
                } else {
                    if (output.size().toLong() + count > MAX_ITXT_OUTPUT_BYTES) {
                        throw PngFormatException("png_itxt_decompression_limit", "iTXt decompressed output exceeds 16 MiB")
                    }
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun textData(key: String, value: String): ByteArray = (key + "\u0000" + value).toByteArray(Charsets.ISO_8859_1)

    private fun write(chunks: List<Chunk>): ByteArray {
        val output = ByteArrayOutputStream()
        output.write(SIGNATURE)
        for (chunk in chunks) {
            val type = chunk.type.toByteArray(Charsets.ISO_8859_1)
            output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(chunk.data.size).array())
            output.write(type)
            output.write(chunk.data)
            output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(CRC32().apply { update(type); update(chunk.data) }.value.toInt()).array())
        }
        return output.toByteArray()
    }

    companion object {
        private const val MAX_ITXT_OUTPUT_BYTES = 16L * 1024L * 1024L
        private val SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        fun isPng(bytes: ByteArray): Boolean = bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(SIGNATURE)
    }
}
