package com.stmini.core.storage.codec

import com.stmini.core.model.ByteSink
import com.stmini.core.model.ByteSource
import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImportWarning
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Metadata for an embedded asset resolved from a container archive. */
data class DecodedAsset(
    val type: String,
    val name: String,
    val ext: String,
    val zipPath: String,
    val order: Int,
)

/** A decoded card together with its original JSON and container metadata. */
data class DecodedCard(
    val rawJson: RawJsonDocument,
    val rawJsonBytes: ByteArray,
    val format: CardContainerFormat,
    val specVersion: CardSpecVersion,
    val fileName: String? = null,
    val warnings: List<ImportWarning> = emptyList(),
    val originalContainer: ByteArray? = null,
    val byafPrimaryCharacterPath: String? = null,
    val resolvedAssets: List<DecodedAsset> = emptyList(),
    val mainAssetPath: String? = null,
    val originalJsonDocument: RawJsonDocument? = null,
) {
    val rawJsonDocument: RawJsonDocument get() = rawJson
    /** Alias retained for callers that use the CharX terminology. */
    val charxAssets: List<DecodedAsset> get() = resolvedAssets
    fun withDocument(document: RawJsonDocument): DecodedCard = copy(rawJson = document, rawJsonBytes = byteArrayOf())
}

data class CardValidationResult(val valid: Boolean, val version: CardSpecVersion? = null, val error: String? = null)

data class CardEncodeOptions(val fileName: String? = null)

interface CardCodec {
    fun decode(bytes: ByteArray, fileName: String? = null): DomainResult<DecodedCard>
    fun encode(card: DecodedCard, options: CardEncodeOptions = CardEncodeOptions()): DomainResult<ByteArray>
}

class CardCodecFacade(
    private val png: PngCardCodec = PngCardCodec(),
    private val charx: CharxCardCodec = CharxCardCodec(),
    private val byaf: ByafCardCodec = ByafCardCodec(),
    private val json: JsonCardCodec = JsonCardCodec(),
) {
    fun decode(bytes: ByteArray, fileName: String? = null): DomainResult<DecodedCard> {
        val lower = fileName.orEmpty().lowercase()
        val codec = when {
            PngCardCodec.isPng(bytes) || lower.endsWith(".png") -> png
            lower.endsWith(".charx") -> charx
            lower.endsWith(".byaf") -> byaf
            lower.endsWith(".json") -> json
            ZipSupport.isZip(bytes) -> if (ZipSupport.hasEntry(bytes, "manifest.json")) byaf else charx
            else -> json
        }
        return codec.decode(bytes, fileName)
    }

    suspend fun decode(source: ByteSource, fileName: String? = null): DomainResult<DecodedCard> = decode(source.readAll(), fileName)
    fun encode(card: DecodedCard, format: CardContainerFormat, options: CardEncodeOptions = CardEncodeOptions()): DomainResult<ByteArray> = when (format) {
        CardContainerFormat.PNG -> png.encode(card, options)
        CardContainerFormat.CHARX -> charx.encode(card, options)
        CardContainerFormat.BYAF -> byaf.encode(card, options)
        CardContainerFormat.JSON -> json.encode(card, options)
    }
    suspend fun encode(card: DecodedCard, format: CardContainerFormat, sink: ByteSink, options: CardEncodeOptions = CardEncodeOptions()): DomainResult<Unit> =
        when (val result = encode(card, format, options)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> { sink.write(result.value); DomainResult.Ok(Unit) }
        }
}

internal fun validationError(code: String, message: String = code): DomainResult.Err = DomainResult.Err(DomainError.Validation(code, message))
internal fun jsonObjectOf(card: DecodedCard): JsonObject? = card.rawJson.root as? JsonObject
internal fun specVersion(root: JsonElement): CardSpecVersion? {
    val obj = root as? JsonObject ?: return null
    val spec = (obj["spec"] as? JsonPrimitive)?.content
    val version = (obj["spec_version"] as? JsonPrimitive)?.content
    return when {
        spec == "chara_card_v3" && version?.toDoubleOrNull()?.let { it >= 3.0 && it < 4.0 } == true -> CardSpecVersion.V3
        spec == "chara_card_v2" && version == "2.0" -> CardSpecVersion.V2
        listOf("name", "description", "personality", "scenario", "first_mes", "mes_example").all { obj.containsKey(it) } -> CardSpecVersion.V1
        else -> null
    }
}
internal fun jsonBytes(card: DecodedCard): ByteArray = if (card.rawJsonBytes.isNotEmpty()) card.rawJsonBytes.copyOf() else card.rawJson.root.toString().toByteArray(Charsets.UTF_8)

/** Parsing tolerance belongs at codec boundaries. The original bytes remain available for lossless export. */
internal fun normalizedJsonBytes(bytes: ByteArray): ByteArray {
    var start = 0
    if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) start = 3
    val text = bytes.copyOfRange(start, bytes.size).toString(Charsets.UTF_8)
        .removePrefix("\uFEFF")
        .trimEnd { it.isWhitespace() }
    return text.toByteArray(Charsets.UTF_8)
}

internal fun parseJsonDocument(bytes: ByteArray): RawJsonDocument =
    RawJsonDocument.fromJsonString(normalizedJsonBytes(bytes).toString(Charsets.UTF_8))

internal fun tolerantSpecVersion(document: RawJsonDocument): CardSpecVersion? {
    CardValidator.validate(document).version?.let { return it }
    val root = document.root as? JsonObject ?: return null
    val spec = (root["spec"] as? JsonPrimitive)?.content
    val version = (root["spec_version"] as? JsonPrimitive)?.content
    if (spec == "chara_card_v2" && version == "2.0") {
        val data = root["data"] as? JsonObject ?: return null
        val required = listOf("name", "description", "personality", "scenario", "first_mes", "mes_example",
            "creator_notes", "system_prompt", "post_history_instructions", "alternate_greetings", "tags",
            "creator", "character_version", "extensions")
        if (required.any { !data.containsKey(it) } || data["extensions"] !is JsonObject) return null
    val greetings = data["alternate_greetings"]
    val tags = data["tags"]
    val book = data["character_book"]
    val hasSupportedQuirk = greetings == JsonNull || tags == JsonNull || book == JsonNull || book == JsonObject(emptyMap())
    if (!hasSupportedQuirk) return null
    if (greetings != null && greetings !is JsonArray && greetings !is JsonNull) return null
    if (tags != null && tags !is JsonArray && tags !is JsonNull) return null
    if (book != null && book != JsonNull && book != JsonObject(emptyMap())) return null
    return CardSpecVersion.V2
    }
    return specVersion(document.root)
}
