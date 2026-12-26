package com.stmini.core.storage.codec

import com.stmini.core.model.RawJsonDocument
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** CCv3 asset descriptor (`data.assets[]`). */
data class Ccv3AssetEntry(
    val type: String = "",
    val uri: String = "",
    val name: String = "",
    val ext: String = "",
)

/** CCv3 extended metadata subset editable without disturbing any other card fields. */
data class Ccv3ExtendedMetadata(
    val nickname: String = "",
    val creatorNotesMultilingual: Map<String, String> = emptyMap(),
    val source: List<String> = emptyList(),
    val assets: List<Ccv3AssetEntry> = emptyList(),
    val groupOnlyGreetings: List<String> = emptyList(),
)

/**
 * Lossless helpers for CCv3 extended metadata (`nickname`, `creator_notes_multilingual`,
 * `source`, `assets`, `group_only_greetings`) and PNG/APNG container inspection / `chara-ext-asset_` chunks.
 * Unrelated JSON keys and non-target PNG chunks (including APNG `acTL`/`fcTL`/`fdAT`) are kept untouched.
 */
object Ccv3CardMetadataHelpers {
    private val PNG_SIGNATURE = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
    private const val EXT_ASSET_PREFIX = "chara-ext-asset_"
    private const val MAX_EXT_ASSET_BYTES = 16 * 1024 * 1024
    private const val MAX_PNG_CHUNKS = 100_000

    private data class RawPngChunk(val type: String, val rawBytes: ByteArray, val data: ByteArray)

    fun isApng(bytes: ByteArray): Boolean {
        if (!hasPngSignature(bytes)) return false
        val chunks = runCatching { readRawChunks(bytes) }.getOrNull() ?: return false
        return chunks.any { it.type == "acTL" }
    }

    fun extractPngChunkTypes(bytes: ByteArray): List<String> {
        if (!hasPngSignature(bytes)) return emptyList()
        val types = ArrayList<String>()
        var position = 8
        while (position + 12 <= bytes.size && types.size < MAX_PNG_CHUNKS) {
            val length = ByteBuffer.wrap(bytes, position, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > bytes.size - position - 12) break
            val type = String(bytes, position + 4, 4, Charsets.ISO_8859_1)
            types += type
            position += length + 12
            if (type == "IEND") break
        }
        return types
    }

    /**
     * Writes or replaces `chara-ext-asset_:<id>` base64 `tEXt` chunks before `IEND`.
     * All other chunks (APNG frames, `iCCP`, `pHYs`, unknown ancillary chunks, `chara`/`ccv3`)
     * keep their exact original bytes and CRC32 values.
     */
    fun upsertPngExtAssets(pngBytes: ByteArray, extAssets: Map<String, ByteArray>): ByteArray {
        require(hasPngSignature(pngBytes)) { "Invalid PNG signature" }
        val chunks = readRawChunks(pngBytes)
        val normalizedNew = LinkedHashMap<String, ByteArray>()
        for ((rawKey, value) in extAssets) {
            val key = normalizeExtAssetId(rawKey) ?: throw IllegalArgumentException("Invalid ext asset key: $rawKey")
            require(value.size <= MAX_EXT_ASSET_BYTES) { "Ext asset exceeds size limit: $key" }
            normalizedNew[key] = value
        }

        val out = ArrayList<RawPngChunk>(chunks.size + normalizedNew.size)
        for (chunk in chunks) {
            if (normalizedNew.isNotEmpty() && (chunk.type == "tEXt" || chunk.type == "iTXt")) {
                val keyword = runCatching { textKeyword(chunk.data) }.getOrNull()
                val existingId = keyword?.let { normalizeExtAssetId(it) }
                if (existingId != null && normalizedNew.containsKey(existingId)) {
                    continue
                }
            }
            out += chunk
        }

        if (normalizedNew.isNotEmpty()) {
            val iendIndex = out.indexOfLast { it.type == "IEND" }.let { if (it >= 0) it else out.size }
            val insert = ArrayList<RawPngChunk>(normalizedNew.size)
            for ((id, bytes) in normalizedNew) {
                val keyword = "$EXT_ASSET_PREFIX:$id"
                val textData = keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) +
                    Base64.getEncoder().encodeToString(bytes).toByteArray(Charsets.ISO_8859_1)
                insert += RawPngChunk("tEXt", buildChunk("tEXt", textData), textData)
            }
            out.addAll(iendIndex, insert)
        }

        val output = ByteArrayOutputStream()
        output.write(PNG_SIGNATURE)
        for (chunk in out) output.write(chunk.rawBytes)
        return output.toByteArray()
    }

    fun extractPngExtAssets(pngBytes: ByteArray): Map<String, ByteArray> =
        PngCardCodec().extractEmbeddedAssets(pngBytes)

    fun readExtendedMetadata(raw: RawJsonDocument): Ccv3ExtendedMetadata {
        val root = raw.root as? JsonObject ?: return Ccv3ExtendedMetadata()
        val data = root["data"] as? JsonObject
        fun field(key: String): JsonElement? = data?.get(key) ?: root[key]

        val nickname = (field("nickname") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val multilingual = LinkedHashMap<String, String>()
        (field("creator_notes_multilingual") as? JsonObject)?.forEach { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { multilingual[k] = it }
        }
        val source = stringList(field("source"))
        val assets = (field("assets") as? JsonArray)?.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            Ccv3AssetEntry(
                type = (obj["type"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                uri = (obj["uri"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ext = (obj["ext"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            )
        }.orEmpty()
        val groupOnly = stringList(field("group_only_greetings"))
        return Ccv3ExtendedMetadata(
            nickname = nickname,
            creatorNotesMultilingual = multilingual,
            source = source,
            assets = assets,
            groupOnlyGreetings = groupOnly,
        )
    }

    /**
     * Patches only the 5 CCv3 extended metadata keys inside `data` (or root when no `data` object exists),
     * preserving every other key and unknown keys inside existing `assets` entries.
     */
    fun patchExtendedMetadata(raw: RawJsonDocument, metadata: Ccv3ExtendedMetadata): RawJsonDocument {
        val root = raw.root as? JsonObject ?: return raw
        val hasData = root["data"] is JsonObject
        val originalTarget: JsonObject = if (hasData) root.getValue("data") as JsonObject else root
        val updatedTarget = LinkedHashMap(originalTarget)

        if (metadata.nickname.isNotEmpty()) {
            updatedTarget["nickname"] = JsonPrimitive(metadata.nickname)
        } else {
            updatedTarget.remove("nickname")
        }

        val cleanNotes = metadata.creatorNotesMultilingual.filterKeys { it.isNotBlank() }
        if (cleanNotes.isNotEmpty()) {
            val obj = LinkedHashMap<String, JsonElement>()
            for ((k, v) in cleanNotes) obj[k] = JsonPrimitive(v)
            updatedTarget["creator_notes_multilingual"] = JsonObject(obj)
        } else {
            updatedTarget.remove("creator_notes_multilingual")
        }

        val cleanSource = metadata.source.filter { it.isNotBlank() }
        if (cleanSource.isNotEmpty()) updatedTarget["source"] = JsonArray(cleanSource.map(::JsonPrimitive))
        else updatedTarget.remove("source")

        if (metadata.assets.isNotEmpty()) {
            val oldAssets = originalTarget["assets"] as? JsonArray
            val arr = metadata.assets.mapIndexed { index, entry ->
                val merged = LinkedHashMap<String, JsonElement>()
                (oldAssets?.getOrNull(index) as? JsonObject)?.let { merged.putAll(it) }
                merged["type"] = JsonPrimitive(entry.type)
                merged["uri"] = JsonPrimitive(entry.uri)
                merged["name"] = JsonPrimitive(entry.name)
                merged["ext"] = JsonPrimitive(entry.ext)
                JsonObject(merged)
            }
            updatedTarget["assets"] = JsonArray(arr)
        } else {
            updatedTarget.remove("assets")
        }

        val cleanGreetings = metadata.groupOnlyGreetings.filter { it.isNotBlank() }
        if (cleanGreetings.isNotEmpty()) updatedTarget["group_only_greetings"] = JsonArray(cleanGreetings.map(::JsonPrimitive))
        else updatedTarget.remove("group_only_greetings")

        val newRoot = if (hasData) {
            LinkedHashMap(root).apply { put("data", JsonObject(updatedTarget)) }
        } else {
            updatedTarget
        }
        return RawJsonDocument.fromJsonObject(JsonObject(newRoot))
    }

    /** Builds FieldPatch-style path/value updates relative to the target (`data` or root) object. */
    fun extendedMetadataPatchValues(
        original: RawJsonDocument,
        metadata: Ccv3ExtendedMetadata,
    ): List<Pair<List<String>, JsonElement?>> {
        val patched = patchExtendedMetadata(original, metadata)
        val root = original.root as? JsonObject ?: return emptyList()
        val patchedRoot = patched.root as? JsonObject ?: return emptyList()
        val hasData = root["data"] is JsonObject && patchedRoot["data"] is JsonObject
        val prefix = if (hasData) listOf("data") else emptyList()
        val origTarget = if (hasData) root.getValue("data") as JsonObject else root
        val nextTarget = if (hasData) patchedRoot.getValue("data") as JsonObject else patchedRoot
        val keys = listOf("nickname", "creator_notes_multilingual", "source", "assets", "group_only_greetings")
        return keys.map { key -> (prefix + key) to nextTarget[key] }.filter { (path, next) ->
            val cur = origTarget[path.last()]
            !(cur == null && next == null) && cur != next
        }
    }

    private fun stringList(element: JsonElement?): List<String> = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> element.contentOrNull?.let(::listOf).orEmpty()
        else -> emptyList()
    }

    private fun hasPngSignature(bytes: ByteArray): Boolean =
        bytes.size >= 8 && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] }

    private fun readRawChunks(bytes: ByteArray): List<RawPngChunk> {
        val list = ArrayList<RawPngChunk>()
        var position = 8
        while (position + 12 <= bytes.size) {
            if (list.size >= MAX_PNG_CHUNKS) throw IllegalArgumentException("Too many PNG chunks")
            val length = ByteBuffer.wrap(bytes, position, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > bytes.size - position - 12) {
                throw IllegalArgumentException("Invalid PNG chunk bounds")
            }
            val type = String(bytes, position + 4, 4, Charsets.ISO_8859_1)
            val data = bytes.copyOfRange(position + 8, position + 8 + length)
            val raw = bytes.copyOfRange(position, position + 12 + length)
            list += RawPngChunk(type, raw, data)
            position += length + 12
            if (type == "IEND") break
        }
        return list
    }

    private fun buildChunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value
        val buffer = ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(data.size)
        buffer.put(typeBytes)
        buffer.put(data)
        buffer.putInt(crc.toInt())
        return buffer.array()
    }

    private fun textKeyword(data: ByteArray): String? {
        val zero = data.indexOf(0)
        if (zero <= 0 || zero > 79) return null
        return String(data, 0, zero, Charsets.ISO_8859_1)
    }

    private fun normalizeExtAssetId(rawKey: String): String? {
        var key = rawKey.trim()
        if (key.startsWith(EXT_ASSET_PREFIX, ignoreCase = true)) {
            key = key.substring(EXT_ASSET_PREFIX.length).removePrefix(":")
        }
        if (key.isEmpty() || key.indexOf('\u0000') >= 0 || key.any { it.code > 255 }) return null
        if (key.length + EXT_ASSET_PREFIX.length + 1 > 79) return null
        return key
    }
}

fun isApng(bytes: ByteArray): Boolean = Ccv3CardMetadataHelpers.isApng(bytes)
fun extractPngChunkTypes(bytes: ByteArray): List<String> = Ccv3CardMetadataHelpers.extractPngChunkTypes(bytes)
fun upsertPngExtAssets(pngBytes: ByteArray, extAssets: Map<String, ByteArray>): ByteArray =
    Ccv3CardMetadataHelpers.upsertPngExtAssets(pngBytes, extAssets)
fun readExtendedMetadata(raw: RawJsonDocument): Ccv3ExtendedMetadata = Ccv3CardMetadataHelpers.readExtendedMetadata(raw)
fun patchExtendedMetadata(raw: RawJsonDocument, metadata: Ccv3ExtendedMetadata): RawJsonDocument =
    Ccv3CardMetadataHelpers.patchExtendedMetadata(raw, metadata)
