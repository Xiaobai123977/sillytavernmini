package com.stmini.app.di

import com.stmini.core.engine.worldinfo.*
import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class Batch7WiTriggeredAndToolboxTest {
    @Test fun `wi-triggered text and json output with chat scoped traces`() = runBlocking {
        val dir = Files.createTempDirectory("batch7-wi-").toFile()
        try {
            val container = StminiAppContainer(dir)
            val character = ok(container.characterFacade.createCharacter("Batch7Char"))
            val session = ok(container.chatFacade.createSession(character.summary.id))
            val empty = text(container.stscriptExecutor.execute("/wi-triggered"))
            assertTrue(empty.contains("未激活"))
            val trace = WorldInfoActivationTrace("7", "book", "森林设定", WorldInfoActivationReason.KEYWORD, matchedPrimaryKeys = listOf("森林"), estimatedTokens = 18)
            WorldInfoTraceStore.shared.record(session.summary.id.value, trace = trace, traces = listOf(trace), totalTokens = 120)
            val plain = text(container.stscriptExecutor.execute("/wi-triggered"))
            assertTrue(plain.contains("森林设定") && plain.contains("关键词命中") && plain.contains("18 词元"))
            val json = Json.parseToJsonElement(text(container.stscriptExecutor.execute("/wi-triggered format=json"))) as JsonObject
            assertEquals(1, (json["count"] as JsonPrimitive).int)
            assertEquals("森林设定", ((json["entries"] as JsonArray)[0] as JsonObject)["comment"]!!.jsonPrimitive.content)
            assertEquals(session.summary.id.value, (json["chatId"] as JsonPrimitive).content)
            WorldInfoTraceStore.shared.clear(session.summary.id.value)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `trace store isolates chat ids`() {
        val store = WorldInfoTraceStore()
        store.record("a", totalTokens = 5)
        assertNotNull(store.latestFor("a"))
        assertNull(store.latestFor("b"))
        assertTrue(store.clear("a"))
        assertNull(store.latestFor("a"))
    }

    @Test fun `worldbook editor search replace helper is lossless`() {
        val doc = RawJsonDocument.fromJsonString("{\"entries\":{\"1\":{\"comment\":\"旧标题\",\"key\":[\"旧词\"],\"content\":\"旧正文\",\"extensions\":{\"extra\":9},\"enabled\":true}}}")
        val found = WorldInfoSearchReplace.search(doc, WorldInfoSearchOptions("旧", setOf(WorldInfoSearchField.COMMENT)))
        assertEquals(1, (found as DomainResult.Ok).value.totalMatches)
        val replaced = WorldInfoSearchReplace.replace(doc, WorldInfoSearchOptions("旧", setOf(WorldInfoSearchField.COMMENT)), "新")
        val root = (replaced as DomainResult.Ok).value.document.root.jsonObject
        val entry = root["entries"]!!.jsonObject["1"]!!.jsonObject
        assertEquals("新标题", entry["comment"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(9), entry["extensions"]!!.jsonObject["extra"])
        assertEquals(JsonPrimitive(true), entry["enabled"])
    }

    private fun <T> ok(result: DomainResult<T>): T = when (result) {
        is DomainResult.Ok -> result.value
        is DomainResult.Err -> error(result.error.code + ": " + result.error.message)
    }

    private fun text(result: DomainResult<ScriptExecutionResult>): String = when (result) {
        is DomainResult.Ok -> result.value.output.orEmpty()
        is DomainResult.Err -> error(result.error.code + ": " + result.error.message)
    }
}
