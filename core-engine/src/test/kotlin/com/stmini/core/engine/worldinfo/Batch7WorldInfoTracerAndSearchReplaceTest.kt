package com.stmini.core.engine.worldinfo

import com.stmini.core.engine.prompt.AssembledPrompt
import com.stmini.core.engine.prompt.PromptInputs
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.prompt.PromptSourceKind
import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch7WorldInfoTracerAndSearchReplaceTest {
    private val sampleBook = """
        {
          "name": "测试世界书",
          "custom_unknown": {"keep": true},
          "entries": {
            "1": {
              "uid": 1,
              "comment": "森林设定",
              "key": ["森林", "树林"],
              "keysecondary": ["古老"],
              "content": "森林里有一条小溪，小溪旁是森林小屋。",
              "extensions": {"position": 0, "extra_flag": 42},
              "enabled": true,
              "disable": false,
              "unknown_field": "must_survive"
            },
            "2": {
              "uid": 2,
              "comment": "城市设定",
              "keys": ["城市"],
              "secondary_keys": ["霓虹"],
              "entry": "城市里有一座高塔。",
              "extensions": {"key": ["都市"], "keysecondary": ["夜色"]},
              "enabled": false
            }
          }
        }
    """.trimIndent()

    @Test fun `literal search counts matches per field and returns preview snippets`() {
        val doc = RawJsonDocument.fromJsonString(sampleBook)
        val result = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "森林", caseSensitive = false),
        ) as DomainResult.Ok
        assertEquals(1, result.value.matchedEntryCount)
        assertEquals(4, result.value.totalMatches)
        val hit = result.value.entries.single()
        assertEquals("1", hit.storageKey)
        assertEquals("森林设定", hit.comment)
        assertTrue(hit.fields.any { it.field == WorldInfoSearchField.COMMENT && it.count == 1 })
        assertTrue(hit.fields.any { it.field == WorldInfoSearchField.PRIMARY_KEYS && it.count == 1 })
        assertTrue(hit.fields.any { it.field == WorldInfoSearchField.CONTENT && it.count == 2 })
        assertTrue(hit.fields.any { it.preview.contains("森林") })
    }

    @Test fun `field selection and case sensitivity constrain search`() {
        val doc = RawJsonDocument.fromJsonString(sampleBook)
        val onlyComment = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "森林", fields = setOf(WorldInfoSearchField.COMMENT)),
        ) as DomainResult.Ok
        assertEquals(1, onlyComment.value.totalMatches)
        assertEquals(WorldInfoSearchField.COMMENT, onlyComment.value.entries.single().fields.single().field)

        val sensitive = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "forest", fields = setOf(WorldInfoSearchField.CONTENT), caseSensitive = true),
        ) as DomainResult.Ok
        assertEquals(0, sensitive.value.totalMatches)
    }

    @Test fun `array entries and extensions keys are searchable and losslessly replaced`() {
        val json = """
            {"entries": [
              {"uid": 7, "comment": "A", "key": ["alpha"], "content": "alpha beta alpha",
               "extensions": {"keysecondary": ["gamma"]}, "custom_z": 123, "enabled": true}
            ]}
        """.trimIndent()
        val doc = RawJsonDocument.fromJsonString(json)
        val search = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "alpha", fields = setOf(WorldInfoSearchField.PRIMARY_KEYS, WorldInfoSearchField.CONTENT)),
        ) as DomainResult.Ok
        assertEquals(3, search.value.totalMatches)
        val replaced = WorldInfoSearchReplace.replace(
            doc,
            WorldInfoSearchOptions(query = "alpha", fields = setOf(WorldInfoSearchField.CONTENT)),
            "omega",
        ) as DomainResult.Ok
        assertEquals(1, replaced.value.totalReplacements)
        assertEquals(1, replaced.value.modifiedEntryCount)
        val root = replaced.value.document.root.jsonObject
        val entry = root["entries"]!!.jsonArray[0].jsonObject
        assertEquals("omega beta omega", entry["content"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(123), entry["custom_z"])
        assertEquals(JsonPrimitive(true), entry["enabled"])
        assertEquals("alpha", entry["key"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("gamma", entry["extensions"]!!.jsonObject["keysecondary"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test fun `regex search translates ICU patterns and invalid regex returns validation error`() {
        val doc = RawJsonDocument.fromJsonString(sampleBook)
        val ok = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "森{1}林", useRegex = true, fields = setOf(WorldInfoSearchField.CONTENT)),
        ) as DomainResult.Ok
        assertEquals(2, ok.value.totalMatches)
        val bad = WorldInfoSearchReplace.replace(
            doc,
            WorldInfoSearchOptions(query = "([unclosed", useRegex = true),
            "x",
        )
        assertTrue(bad is DomainResult.Err)
        assertEquals("worldinfo_invalid_regex", (bad as DomainResult.Err).error.code)
        val badBrace = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "a{b}c", useRegex = true),
        )
        assertTrue(badBrace is DomainResult.Ok)
    }

    @Test fun `batch replace preserves unknown fields extensions and enabled flags`() {
        val doc = RawJsonDocument.fromJsonString(sampleBook)
        val result = WorldInfoSearchReplace.replace(
            doc,
            WorldInfoSearchOptions(query = "森林", fields = WorldInfoSearchField.DEFAULT_SET),
            "密林",
        ) as DomainResult.Ok
        assertEquals(3, result.value.totalReplacements)
        assertEquals(1, result.value.modifiedEntryCount)
        val root = result.value.document.root.jsonObject
        assertEquals(JsonPrimitive(true), root["custom_unknown"]!!.jsonObject["keep"])
        val e1 = root["entries"]!!.jsonObject["1"]!!.jsonObject
        assertEquals("密林设定", e1["comment"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(42), e1["extensions"]!!.jsonObject["extra_flag"])
        assertEquals(JsonPrimitive(true), e1["enabled"])
        assertEquals(JsonPrimitive("must_survive"), e1["unknown_field"])
        assertEquals("密林", e1["key"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("密林里有一条小溪，小溪旁是密林小屋。", e1["content"]!!.jsonPrimitive.content)
        val e2 = root["entries"]!!.jsonObject["2"]!!.jsonObject
        assertEquals(JsonPrimitive(false), e2["enabled"])
    }

    @Test fun `bounded caps prevent unbounded work`() {
        val entries = buildJsonObject {
            repeat(30) { i -> put(i.toString(), buildJsonObject { put("comment", "item"); put("content", "alpha alpha") }) }
        }
        val doc = RawJsonDocument.of(buildJsonObject { put("entries", entries) })
        val result = WorldInfoSearchReplace.search(
            doc,
            WorldInfoSearchOptions(query = "alpha", maxEntries = 5, maxMatches = 7),
        ) as DomainResult.Ok
        assertTrue(result.value.matchedEntryCount <= 5)
        assertTrue(result.value.truncated)
        val replaced = WorldInfoSearchReplace.replace(
            doc,
            WorldInfoSearchOptions(query = "alpha", maxMatches = 3),
            "beta",
        ) as DomainResult.Ok
        assertEquals(3, replaced.value.totalReplacements)
        assertTrue(replaced.value.truncated)
    }

    @Test fun `trace store is chat scoped and bounded LRU`() {
        val store = WorldInfoTraceStore(maxChats = 3)
        val trace = WorldInfoActivationTrace(
            uid = "1", source = "book", comment = "森林", reason = WorldInfoActivationReason.KEYWORD,
            matchedPrimaryKeys = listOf("森林"), estimatedTokens = 12,
        )
        store.record("chat-a", trace = trace, totalTokens = 100)
        assertEquals(1, store.latestFor("chat-a")!!.activeCount)
        assertNull(store.latestFor("chat-b"))
        store.record("chat-b")
        store.record("chat-c")
        store.record("chat-d")
        assertNull(store.latestFor("chat-a"))
        assertEquals(3, store.snapshotsFlow.value.size)
        assertTrue(store.clear("chat-d"))
        assertEquals(2, store.snapshotsFlow.value.size)
    }

    @Test fun `PromptManager emits backward compatible segment sources for worldbook and authors note`() {
        val preset = OpenAiPresetParser.parse(
            RawJsonDocument.fromJsonString(
                """{"prompts":[{"identifier":"system","name":"System","role":"system","content":"SYS","system_prompt":true},
                    {"identifier":"worldInfoBefore","name":"World Info","role":"system","content":"","system_prompt":true,"marker":true},
                    {"identifier":"chatHistory","name":"Chat History","role":"user","content":"","marker":true}],
                    "prompt_order":[{"character_id":100001,"order":[{"identifier":"system","enabled":true},{"identifier":"worldInfoBefore","enabled":true},{"identifier":"chatHistory","enabled":true}]}]}""",
            ),
        )
        val manager = PromptManager(tokenCounter = { it.length })
        val assembled = manager.assemble(
            preset,
            PromptInputs(
                worldInfoBefore = listOf("世界书内容"),
                authorNote = "作者注释",
                authorNotePosition = 0,
                chatHistory = listOf(PromptMessage("user", JsonPrimitive("你好"))),
                promptInjections = listOf(com.stmini.core.engine.prompt.PromptInjectionSpec("mem", "记忆内容", "after", 4, "system")),
            ),
        )
        assertTrue(AssembledPrompt(emptyList(), "", 0, 0).segmentSources.isEmpty())
        val kinds = assembled.segmentSources.map { it.sourceKind }
        assertTrue(PromptSourceKind.WORLDBOOK in kinds)
        assertTrue(PromptSourceKind.AUTHORS_NOTE in kinds)
        assertTrue(PromptSourceKind.HISTORY in kinds)
        assertTrue(PromptSourceKind.INJECTION in kinds)
        assertTrue(assembled.segmentSources.all { it.tokens >= 0 && it.index >= 0 })
    }
}