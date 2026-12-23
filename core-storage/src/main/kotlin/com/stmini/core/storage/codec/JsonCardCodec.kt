package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.Json

class JsonCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val raw = bytes.copyOf()
        val doc = parseJsonDocument(raw)
        val detected = tolerantSpecVersion(doc) ?: return validationError("invalid_card", CardValidator.lastValidationError ?: "invalid card")
        DomainResult.Ok(DecodedCard(doc, raw, CardContainerFormat.JSON, detected, fileName))
    } catch (e: Exception) { validationError("invalid_json", e.message ?: "invalid JSON") }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = DomainResult.Ok(
        if (card.rawJsonBytes.isNotEmpty()) card.rawJsonBytes.copyOf() else jsonBytes(card)
    )
}
