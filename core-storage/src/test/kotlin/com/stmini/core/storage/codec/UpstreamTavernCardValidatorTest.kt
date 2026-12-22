package com.stmini.core.storage.codec

import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.stream.Stream

/** The 29 upstream TavernCardValidator test declarations, including loop cases. */
class UpstreamTavernCardValidatorTest {
    @ParameterizedTest(name = "validate {0}")
    @MethodSource("validateCases")
    fun `validate cases`(name: String, json: String, expected: CardSpecVersion?, error: String?, lastError: String?) {
        val result = CardValidator.validate(document(json))
        assertEquals(expected, result.version)
        assertEquals(expected != null, result.valid)
        assertEquals(error, result.error)
        assertEquals(lastError, CardValidator.lastValidationError)
    }

    @ParameterizedTest(name = "V1 missing {0}")
    @ValueSource(strings = ["name", "description", "personality", "scenario", "first_mes", "mes_example"])
    fun `V1 rejects each missing required field`(field: String) {
        val root = makeV1().toMutableMap()
        root.remove(field)
        val valid = CardValidator.validateV1(JsonObject(root))
        assertFalse(valid)
        assertEquals(field, CardValidator.lastValidationError)
    }

    @Test fun `V1 accepts all required fields`() {
        assertTrue(CardValidator.validateV1(makeV1()))
        assertNull(CardValidator.lastValidationError)
    }

    @ParameterizedTest(name = "V2 missing {0}")
    @ValueSource(strings = ["name", "description", "personality", "scenario", "first_mes", "mes_example", "creator_notes", "system_prompt", "post_history_instructions", "alternate_greetings", "tags", "creator", "character_version", "extensions"])
    fun `V2 rejects each missing data field`(field: String) {
        val data = makeV2().getValue("data").jsonObject.toMutableMap()
        data.remove(field)
        val root = JsonObject(makeV2().toMutableMap().also { it["data"] = JsonObject(data) })
        val valid = CardValidator.validateV2(root)
        assertFalse(valid)
        assertEquals("data.$field", CardValidator.lastValidationError)
    }

    @ParameterizedTest(name = "V2 {0}")
    @MethodSource("v2Cases")
    fun `V2 structural cases`(name: String, root: JsonObject, valid: Boolean, error: String?) {
        val actualValid = CardValidator.validateV2(root)
        assertEquals(valid, actualValid)
        assertEquals(error, CardValidator.lastValidationError)
    }

    @ParameterizedTest(name = "V3 {0}")
    @MethodSource("v3Cases")
    fun `V3 structural cases`(name: String, json: String, valid: Boolean, expected: CardSpecVersion?, error: String?) {
        val result = CardValidator.validate(document(json))
        assertEquals(valid, result.valid)
        assertEquals(expected, result.version)
        assertEquals(error, result.error)
        val actualValid = CardValidator.validateV3(document(json))
        assertEquals(valid, actualValid)
        assertEquals(error, CardValidator.lastValidationError)
    }

    @Test fun `lastValidationError resets after success`() {
        val invalid = CardValidator.validate(document("{}"))
        assertInvalid(invalid, "spec")
        assertEquals("spec", CardValidator.lastValidationError)
        val valid = CardValidator.validate(document(makeV1().toString()))
        assertTrue(valid.valid)
        assertNull(valid.error)
        assertNull(CardValidator.lastValidationError)
    }

    @Test fun `lastValidationError is null for a successful validation`() {
        val result = CardValidator.validate(document(makeV1().toString()))
        assertTrue(result.valid)
        assertNull(result.error)
        assertNull(CardValidator.lastValidationError)
    }

    private fun assertInvalid(result: CardValidationResult, expectedError: String) {
        assertFalse(result.valid)
        assertEquals(expectedError, result.error)
    }

    private fun document(json: String): RawJsonDocument = RawJsonDocument.fromJsonString(json)

    companion object {
        private fun makeV1(): JsonObject = buildJsonObject {
            put("name", "")
            put("description", "")
            put("personality", "")
            put("scenario", "")
            put("first_mes", "")
            put("mes_example", "")
        }

        private fun makeV2(): JsonObject = buildJsonObject {
            put("spec", "chara_card_v2")
            put("spec_version", "2.0")
            put("data", buildJsonObject {
                put("name", "")
                put("description", "")
                put("personality", "")
                put("scenario", "")
                put("first_mes", "")
                put("mes_example", "")
                put("creator_notes", "")
                put("system_prompt", "")
                put("post_history_instructions", "")
                put("alternate_greetings", kotlinx.serialization.json.buildJsonArray {})
                put("tags", kotlinx.serialization.json.buildJsonArray {})
                put("creator", "")
                put("character_version", "")
                put("extensions", buildJsonObject {})
            })
        }

        @JvmStatic fun validateCases(): Stream<Arguments> = Stream.of(
            Arguments.of("valid V1", makeV1().toString(), CardSpecVersion.V1, null, null),
            Arguments.of("valid V2", makeV2().toString(), CardSpecVersion.V2, null, "name"),
            Arguments.of("valid V3", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.0\",\"data\":{}}", CardSpecVersion.V3, null, "spec"),
            Arguments.of("empty object", "{}", null, "spec", "spec"),
            Arguments.of("V1 takes precedence", "${makeV1().toString().dropLast(1)},\"spec\":\"chara_card_v2\",\"spec_version\":\"2.0\",\"data\":${makeV2().getValue("data")}}", CardSpecVersion.V1, null, null),
        )

        @JvmStatic fun v2Cases(): Stream<Arguments> {
            val base = makeV2()
            fun mutate(vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject {
                val copy = base.toMutableMap()
                fields.forEach { (key, value) -> copy[key] = value }
                return JsonObject(copy)
            }
            val data = base.getValue("data").jsonObject
            fun withData(vararg changes: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject = mutate("data" to JsonObject(data.toMutableMap().also { changes.forEach { (key, value) -> it[key] = value } }))
            return Stream.of(
                Arguments.of("valid", base, true, null),
                Arguments.of("wrong spec", mutate("spec" to JsonPrimitive("chara_card_v1")), false, "spec"),
                Arguments.of("wrong version", mutate("spec_version" to JsonPrimitive("1.0")), false, "spec_version"),
                Arguments.of("missing data", JsonObject(base.toMutableMap().also { it.remove("data") }), false, "No tavern card data found"),
                Arguments.of("alternate_greetings type", withData("alternate_greetings" to JsonPrimitive("not an array")), false, null),
                Arguments.of("tags type", withData("tags" to JsonPrimitive("not an array")), false, null),
                Arguments.of("extensions type", withData("extensions" to JsonPrimitive("not an object")), false, null),
                Arguments.of("optional character book", withData("character_book" to buildJsonObject { put("extensions", buildJsonObject {}); put("entries", kotlinx.serialization.json.buildJsonArray {}) }), true, null),
                Arguments.of("null character book is absent", withData("character_book" to kotlinx.serialization.json.JsonNull), true, null),
                Arguments.of("book missing entries", withData("character_book" to buildJsonObject { put("extensions", buildJsonObject {}) }), false, "data.character_book.entries"),
                Arguments.of("book missing extensions", withData("character_book" to buildJsonObject { put("entries", kotlinx.serialization.json.buildJsonArray {}) }), false, "data.character_book.extensions"),
                Arguments.of("book entries type", withData("character_book" to buildJsonObject { put("extensions", buildJsonObject {}); put("entries", "not array") }), false, "data.character_book.entries"),
                Arguments.of("book extensions type", withData("character_book" to buildJsonObject { put("extensions", "not object"); put("entries", kotlinx.serialization.json.buildJsonArray {}) }), false, "data.character_book.extensions"),
            )
        }

        @JvmStatic fun v3Cases(): Stream<Arguments> = Stream.of(
        Arguments.of("valid", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.0\",\"data\":{}}", true, CardSpecVersion.V3, null),
            Arguments.of("wrong spec", "{\"spec\":\"chara_card_v2\",\"spec_version\":\"3.0\",\"data\":{}}", false, null, "spec"),
            Arguments.of("below 3", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"2.9\",\"data\":{}}", false, null, "spec_version"),
            Arguments.of("at 4", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"4.0\",\"data\":{}}", false, null, "spec_version"),
            Arguments.of("3.5", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.5\",\"data\":{}}", true, CardSpecVersion.V3, null),
            Arguments.of("Number array coercion", "{\"spec\":\"chara_card_v3\",\"spec_version\":[3],\"data\":[]}", true, CardSpecVersion.V3, null),
            Arguments.of("empty array Number is zero", "{\"spec\":\"chara_card_v3\",\"spec_version\":[],\"data\":{}}", false, null, "spec_version"),
            Arguments.of("missing data", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.0\"}", false, null, "No tavern card data found"),
            Arguments.of("non-object data", "{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.0\",\"data\":\"not an object\"}", false, null, "No tavern card data found"),
        )
    }
}
