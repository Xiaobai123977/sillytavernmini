package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.Json

class JsonCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val raw = bytes.copyOf()
        val doc = RawJsonDocument.fromJsonString(raw.toString(Charsets.UTF_8))
        val validation = CardValidator.validate(doc)
        val detected = validation.version ?: specVersion(doc.root)
        if (detected == null) validationError("invalid_card", validation.error ?: "invalid card")
        else DomainResult.Ok(DecodedCard(doc, raw, CardContainerFormat.JSON, detected, fileName))
    } catch (e: Exception) { validationError("invalid_json", e.message ?: "invalid JSON") }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = DomainResult.Ok(
        if (card.rawJsonBytes.isNotEmpty()) card.rawJsonBytes.copyOf() else jsonBytes(card)
    )
}
