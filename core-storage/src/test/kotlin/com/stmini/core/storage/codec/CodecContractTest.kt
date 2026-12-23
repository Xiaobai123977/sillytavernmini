package com.stmini.core.storage.codec

import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CodecContractTest {
    @Test fun `version detection accepts sparse card objects`() {
        val v2 = RawJsonDocument.fromJsonString("{\"spec\":\"chara_card_v2\",\"spec_version\":\"2.0\",\"data\":{\"name\":\"N\"}}")
        val v3 = RawJsonDocument.fromJsonString("{\"data\":{},\"spec\":\"chara_card_v3\"}")
        val v1 = RawJsonDocument.fromJsonString("{\"name\":\"legacy\"}")
        assertEquals(CardSpecVersion.V2, tolerantSpecVersion(v2))
        assertEquals(CardSpecVersion.V3, tolerantSpecVersion(v3))
        assertEquals(CardSpecVersion.V1, tolerantSpecVersion(v1))
        assertEquals(CardSpecVersion.V1, tolerantSpecVersion(RawJsonDocument.fromJsonString("{}")))
    }

    @Test fun `json codec accepts an object and preserves original bytes`() {
        val source = "{ \"unfamiliar\": true }\n".toByteArray()
        val decoded = JsonCardCodec().decode(source, "sparse.json")
        val value = (decoded as com.stmini.core.model.DomainResult.Ok).value
        assertEquals(source.toList(), (JsonCardCodec().encode(value) as com.stmini.core.model.DomainResult.Ok).value.toList())
        assertEquals(JsonObject::class, value.rawJson.root::class)
    }
}
