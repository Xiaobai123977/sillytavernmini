package com.stmini.core.storage.codec

import com.stmini.core.model.ByteSink
import com.stmini.core.model.ByteSource
import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ImportWarning
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonElement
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
) {
    val rawJsonDocument: RawJsonDocument get() = rawJson
    /** Alias retained for callers that use the CharX terminology. */
    val charxAssets: List<DecodedAsset> get() = resolvedAssets
    fun withDocument(document: RawJsonDocument): DecodedCard = copy(rawJson = document, rawJsonBytes = document.root.toString().toByteArray(Charsets.UTF_8))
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
internal fun jsonBytes(card: DecodedCard): ByteArray = card.rawJson.root.toString().toByteArray(Charsets.UTF_8)
