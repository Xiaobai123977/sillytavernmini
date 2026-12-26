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
        val selected = sequenceOf("ccv3", "chara").flatMap { keyword -> matchingTextChunks(chunks, keyword) }
            .mapNotNull { candidate -> runCatching { decodeCandidate(candidate) }.getOrNull() }
            .firstOrNull() ?: return validationError("missing_character_metadata")
        DomainResult.Ok(
            DecodedCard(
                selected.document,
                selected.bytes,
                CardContainerFormat.PNG,
                selected.version,
                fileName,
                originalContainer = bytes,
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
        if (end < 0) chunks += Chunk("IEND", byteArrayOf())
        chunks.addAll(if (end < 0) chunks.lastIndex else end, metadata)
        DomainResult.Ok(write(chunks))
    } catch (e: PngFormatException) {
        validationError(e.code, e.message ?: e.code)
    } catch (e: Exception) {
        validationError("invalid_png", e.message ?: "invalid PNG")
    }

    /**
     * Extracts CCv3 embedded asset chunks (`chara-ext-asset_*` / `chara-ext-asset_:*`) from a PNG/APNG container.
     * Supports both `tEXt` and `iTXt` chunks (including compressed `iTXt`), enforces per-asset and total byte bounds,
     * and skips malformed or unsafe chunks gracefully without mutating the source container.
     */
    fun extractEmbeddedAssets(
        pngBytes: ByteArray,
        maxAssetBytes: Int = MAX_EMBEDDED_ASSET_BYTES,
        maxTotalBytes: Long = MAX_TOTAL_EMBEDDED_ASSET_BYTES,
    ): Map<String, ByteArray> {
        if (maxAssetBytes <= 0 || maxTotalBytes <= 0L || !isPng(pngBytes)) return emptyMap()
        val chunks = runCatching { parse(pngBytes) }.getOrNull() ?: return emptyMap()
        val assets = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L
        for (chunk in chunks) {
            if (chunk.type != "tEXt" && chunk.type != "iTXt") continue
            val rawKeyword = readChunkKeyword(chunk.data) ?: continue
            val normalizedKey = normalizeEmbeddedAssetKey(rawKeyword) ?: continue
            if (assets.containsKey(normalizedKey)) continue
            val text = runCatching { textChunk(chunk.type, chunk.data)?.second }.getOrNull() ?: continue
            val remaining = (maxTotalBytes - totalBytes).coerceAtMost(maxAssetBytes.toLong())
            if (remaining <= 0L) break
            val decoded = decodeBase64Bounded(text, remaining.toInt()) ?: continue
            assets[normalizedKey] = decoded
            totalBytes += decoded.size
        }
        return assets
    }

    /**
     * Extracts a single CCv3 embedded asset chunk matching [assetKey] (with or without `chara-ext-asset_:` / `__asset:` prefix).
     * Avoids Base64-decoding unrelated chunks.
     */
    fun extractEmbeddedAsset(
        pngBytes: ByteArray,
        assetKey: String,
        maxAssetBytes: Int = MAX_EMBEDDED_ASSET_BYTES,
    ): ByteArray? {
        if (maxAssetBytes <= 0 || !isPng(pngBytes)) return null
        val targetKey = normalizeRequestedAssetKey(assetKey) ?: return null
        val chunks = runCatching { parse(pngBytes) }.getOrNull() ?: return null
        var caseInsensitiveFallback: ByteArray? = null
        for (chunk in chunks) {
            if (chunk.type != "tEXt" && chunk.type != "iTXt") continue
            val rawKeyword = readChunkKeyword(chunk.data) ?: continue
            val normalizedKey = normalizeEmbeddedAssetKey(rawKeyword) ?: continue
            val exactMatch = normalizedKey == targetKey
            val ciMatch = !exactMatch && caseInsensitiveFallback == null && normalizedKey.equals(targetKey, ignoreCase = true)
            if (!exactMatch && !ciMatch) continue
            val text = runCatching { textChunk(chunk.type, chunk.data)?.second }.getOrNull() ?: continue
            val decoded = decodeBase64Bounded(text, maxAssetBytes) ?: continue
            if (exactMatch) return decoded
            caseInsensitiveFallback = decoded
        }
        return caseInsensitiveFallback
    }

    private fun readChunkKeyword(data: ByteArray): String? {
        val zero = data.indexOf(0)
        if (zero <= 0 || zero > 79) return null
        return data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1)
    }

    private fun normalizeEmbeddedAssetKey(keyword: String): String? {
        if (!keyword.startsWith(EXT_ASSET_PREFIX, ignoreCase = true)) return null
        val rawSuffix = keyword.substring(EXT_ASSET_PREFIX.length).removePrefix(":")
        return sanitizeAssetKey(rawSuffix)
    }

    private fun normalizeRequestedAssetKey(rawKey: String): String? {
        var trimmed = rawKey.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        trimmed = when {
            lower.startsWith(EXT_ASSET_PREFIX) -> trimmed.substring(EXT_ASSET_PREFIX.length).removePrefix(":")
            lower.startsWith("__asset:") -> trimmed.substring("__asset:".length)
            lower.startsWith("embeded://") -> trimmed.substring("embeded://".length)
            lower.startsWith("embedded://") -> trimmed.substring("embedded://".length)
            else -> trimmed
        }
        return sanitizeAssetKey(trimmed)
    }

    private fun sanitizeAssetKey(raw: String): String? {
        if (raw.isEmpty() || raw.indexOf('\u0000') >= 0) return null
        val slash = raw.replace('\\', '/').trimStart('/')
        if (slash.isEmpty() || Regex("^[A-Za-z]:/").containsMatchIn(slash)) return null
        val segments = mutableListOf<String>()
        for (part in slash.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> return null
                else -> segments += part
            }
        }
        if (segments.isEmpty()) return null
        return segments.joinToString("/")
    }

    private fun decodeBase64Bounded(rawValue: String, maxBytes: Int): ByteArray? {
        val cleaned = buildString(rawValue.length) {
            for (ch in rawValue) {
                if (!ch.isWhitespace()) append(ch)
            }
        }
        if (cleaned.isEmpty()) return null
        val estimatedMaxBytes = ((cleaned.length.toLong() + 3L) / 4L) * 3L
        if (estimatedMaxBytes > maxBytes.toLong() + 3L) return null
        val padded = when (cleaned.length % 4) {
            0 -> cleaned
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> return null
        }
        val decoded = runCatching { Base64.getDecoder().decode(padded) }
            .recoverCatching { Base64.getUrlDecoder().decode(padded) }
            .getOrNull() ?: return null
        if (decoded.size > maxBytes) return null
        return decoded
    }

    private fun convertedV3(json: String): String? = runCatching {
        val root = Json.parseToJsonElement(json) as? kotlinx.serialization.json.JsonObject ?: return null
        JsonObject(root.toMutableMap().also {
            it["spec"] = JsonPrimitive("chara_card_v3")
            it["spec_version"] = JsonPrimitive("3.0")
        }).toString()
    }.getOrNull()

    private fun matchingTextChunks(chunks: List<Chunk>, keyword: String): Sequence<Pair<String, String>> = sequence {
        for (chunk in chunks) {
            if (chunk.type != "tEXt" && chunk.type != "iTXt") continue
            val zero = chunk.data.indexOf(0)
            if (zero <= 0 || zero > 79) continue
            val chunkKeyword = chunk.data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1)
            if (!chunkKeyword.equals(keyword, ignoreCase = true)) continue
            runCatching { textChunk(chunk.type, chunk.data) }.getOrNull()?.let { yield(it) }
        }
    }


    private fun decodeCandidate(text: Pair<String, String>): Candidate {
        val decodedText = text.second.filterNot { it.isWhitespace() }
        val padding = (4 - decodedText.length % 4) % 4
        val decoded = Base64.getDecoder().decode(decodedText + "=".repeat(padding))
        val document = parseJsonDocument(decoded)
        require(document.root is kotlinx.serialization.json.JsonObject) { "Card metadata must be a JSON object" }
        val version = tolerantSpecVersion(document)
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
            if (bytes.size - position < 12) break
            val length = ByteBuffer.wrap(bytes, position, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > bytes.size - position - 12) throw PngFormatException("png_chunk_bounds", "PNG chunk exceeds input")
            val typeBytes = bytes.copyOfRange(position + 4, position + 8)
            val type = typeBytes.toString(Charsets.ISO_8859_1)
            val data = bytes.copyOfRange(position + 8, position + 8 + length)
            result += Chunk(type, data)
            position += length + 12
            if (type == "IEND") {
                sawEnd = true
                break
            }
        }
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

    /** Returns true when [bytes] is a PNG container containing an APNG `acTL` chunk. */
    fun isApng(bytes: ByteArray): Boolean = Ccv3CardMetadataHelpers.isApng(bytes)

    /** Lists PNG chunk types in file order (stops at `IEND`). */
    fun extractPngChunkTypes(bytes: ByteArray): List<String> = Ccv3CardMetadataHelpers.extractPngChunkTypes(bytes)

    /**
     * Upserts `chara-ext-asset_:<id>` base64 `tEXt` chunks before `IEND` while preserving all
     * other chunks (including APNG `acTL`/`fcTL`/`fdAT` and `chara-ext-asset_` siblings) byte-for-byte.
     */
    fun upsertPngExtAssets(pngBytes: ByteArray, extAssets: Map<String, ByteArray>): ByteArray =
        Ccv3CardMetadataHelpers.upsertPngExtAssets(pngBytes, extAssets)

    companion object {
        private const val EXT_ASSET_PREFIX = "chara-ext-asset_"
        private const val MAX_ITXT_OUTPUT_BYTES = 16L * 1024L * 1024L
        const val MAX_EMBEDDED_ASSET_BYTES = 16 * 1024 * 1024
        const val MAX_TOTAL_EMBEDDED_ASSET_BYTES = 64L * 1024L * 1024L
        private val SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        fun isPng(bytes: ByteArray): Boolean = bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(SIGNATURE)
        fun isApng(bytes: ByteArray): Boolean = Ccv3CardMetadataHelpers.isApng(bytes)
        fun extractPngChunkTypes(bytes: ByteArray): List<String> = Ccv3CardMetadataHelpers.extractPngChunkTypes(bytes)
        fun upsertPngExtAssets(pngBytes: ByteArray, extAssets: Map<String, ByteArray>): ByteArray =
            Ccv3CardMetadataHelpers.upsertPngExtAssets(pngBytes, extAssets)
    }
}
