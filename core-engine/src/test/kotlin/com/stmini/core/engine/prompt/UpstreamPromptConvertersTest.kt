package com.stmini.core.engine.prompt

import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Case-by-case JUnit port of all 35 upstream cases for mergeMessages, Claude Messages, and Gemini conversion. */
class UpstreamPromptConvertersTest {
    private val names = PromptNames("Bot", "User")
    private fun msg(role: String, content: String, name: String? = null) = PromptMessage(role, JsonPrimitive(content), name)
    private fun body(message: PromptMessage) = message.content.jsonPrimitive.content

    @Test fun `merge squashes consecutive same-role messages`() {
        val result = PromptConverters.mergeMessages(listOf(msg("user", "A"), msg("user", "B"), msg("assistant", "C")), names)
        assertEquals(2, result.size); assertEquals("A\n\nB", body(result[0]))
    }
    @Test fun `merge inserts placeholder for empty messages`() { val result = PromptConverters.mergeMessages(emptyList(), names); assertEquals(1, result.size); assertEquals("user", result[0].role) }
    @Test fun `merge removes name and prepends non-system name`() { val result = PromptConverters.mergeMessages(listOf(msg("assistant", "dialogue", "NPC")), names); assertEquals("NPC: dialogue", body(result[0])); assertNull(result[0].name) }
    @Test fun `strict merge converts mid-prompt system to user`() { val result = PromptConverters.mergeMessages(listOf(msg("system", "Setup"), msg("system", "More setup"), msg("user", "Hi")), names, strict = true); assertEquals("system", result[0].role); assertEquals(1, result.count { it.role == "system" }) }
    @Test fun `single mode forces all roles to user`() { val result = PromptConverters.mergeMessages(listOf(msg("system", "Setup"), msg("user", "Hello"), msg("assistant", "Response")), names, single = true); assertTrue(result.all { it.role == "user" }) }
    @Test fun `single mode adds character and user names`() { val result = PromptConverters.mergeMessages(listOf(msg("user", "Hello"), msg("assistant", "Hi back")), names, single = true); assertTrue(body(result[0]).contains("User: Hello")); assertTrue(body(result[0]).contains("Bot: Hi back")) }
    @Test fun `tools false removes calls and maps tool role to user`() { val result = PromptConverters.mergeMessages(listOf(PromptMessage("assistant", JsonPrimitive("calling"), toolCalls = JsonArray(listOf(JsonObject(emptyMap())))), PromptMessage("tool", JsonPrimitive("result"), toolCallId = "1")), names); assertNull(result[0].toolCalls); assertTrue(result.any { it.role == "user" && body(it).contains("result") }) }
    @Test fun `merge preserves image URL multimodal parts`() { val image = buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "data:image/png;base64,abc") }) }; val result = PromptConverters.mergeMessages(listOf(PromptMessage("user", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", "Look at this") }, image)))), names); assertTrue(result[0].content is JsonArray); assertTrue(result[0].content.jsonArray.any { it is JsonObject && it["type"]?.jsonPrimitive?.content == "image_url" }) }

    @Test fun `merging consecutive same-role multimodal messages retains structured media`() {
        fun image(url: String) = buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", url) }) }
        fun multimodal(text: String, url: String) = PromptMessage("user", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) }, image(url))))
        val result = PromptConverters.mergeMessages(listOf(multimodal("first", "https://one/image.png"), multimodal("second", "https://two/image.png")))
        assertEquals(1, result.size)
        val parts = result.single().content.jsonArray
        assertEquals(listOf("first", "second"), parts.filterIsInstance<JsonObject>().filter { it["type"]?.jsonPrimitive?.content == "text" }.map { it["text"]!!.jsonPrimitive.content })
        assertEquals(listOf("https://one/image.png", "https://two/image.png"), parts.filterIsInstance<JsonObject>().filter { it["type"]?.jsonPrimitive?.content == "image_url" }.map { it["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content })
    }

    @Test fun `multimodal merge keeps user text that resembles a legacy media token`() {
        val media = buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "https://example/image.png") }) }
        val input = PromptMessage("user", JsonArray(listOf(
            buildJsonObject { put("type", "text"); put("text", "literal __ST_MEDIA_0_1__") },
            media,
        )))
        val parts = PromptConverters.mergeMessages(listOf(input)).single().content.jsonArray
        assertTrue(parts.any { it is JsonObject && it["type"]?.jsonPrimitive?.content == "text" && it["text"]?.jsonPrimitive?.content == "literal __ST_MEDIA_0_1__" })
        assertTrue(parts.any { it == media })
    }

    @Test fun `squash merges adjacent unnamed system messages throughout the list and preserves exclusions`() {
        fun system(content: String, identifier: String? = null, name: String? = null) = PromptMessage("system", JsonPrimitive(content), name, extra = if (identifier == null) JsonObject(emptyMap()) else buildJsonObject { put("identifier", identifier) })
        val result = PromptConverters.squashSystemMessages(listOf(
            msg("user", "hello"), system("one"), system("two"), system("", "empty"), system("named", name = "example"), system("protected", "newChat"), system("three"), system("four"), msg("assistant", "reply")
        ))
        assertEquals(listOf("user:hello", "system:one\ntwo", "system:named", "system:protected", "system:three\nfour", "assistant:reply"), result.map { "${it.role}:${it.content.jsonPrimitive.content}" })
    }

    @Test fun `Claude extracts leading system prompt`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("system", "System instruction"), msg("user", "Hello")), useSystemPrompt = true, names = names); assertEquals(1, result.systemPrompt.size); assertEquals("System instruction", result.systemPrompt[0]["text"]!!.jsonPrimitive.content); assertEquals("user", result.messages[0].role) }
    @Test fun `Claude inserts placeholder if all messages are system`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("system", "Only system")), useSystemPrompt = true, names = names); assertEquals(1, result.messages.size); assertEquals("user", result.messages[0].role) }
    @Test fun `Claude converts remaining system role to user`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "Hi"), msg("system", "Mid-prompt system"), msg("assistant", "Reply")), names = names); assertFalse(result.messages.any { it.role == "system" }) }
    @Test fun `Claude merges consecutive same-role messages`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "A"), msg("user", "B"), msg("assistant", "C")), names = names); assertEquals(1, result.messages.count { it.role == "user" }) }
    @Test fun `Claude converts string content to text part`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "Hello")), names = names); assertEquals("Hello", result.messages[0].content.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content) }
    @Test fun `Claude converts image URL to base64 format`() { val image = buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "data:image/png;base64,abc123") }) }; val result = PromptConverters.convertClaudeMessages(listOf(PromptMessage("user", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", "Look") }, image)))), names = names); val part = result.messages[0].content.jsonArray.first { it.jsonObject["type"]?.jsonPrimitive?.content == "image" }.jsonObject; assertEquals("base64", part["source"]!!.jsonObject["type"]!!.jsonPrimitive.content); assertEquals("image/png", part["source"]!!.jsonObject["media_type"]!!.jsonPrimitive.content); assertEquals("abc123", part["source"]!!.jsonObject["data"]!!.jsonPrimitive.content) }
    @Test fun `Claude moves assistant images to next user message`() { val img = buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "data:image/png;base64,abc") }) }; val result = PromptConverters.convertClaudeMessages(listOf(PromptMessage("assistant", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", "Here is an image") }, img))), msg("user", "Thanks")), names = names); assertTrue(result.messages.filter { it.role == "assistant" }.flatMap { it.content.jsonArray }.none { it.jsonObject["type"]?.jsonPrimitive?.content == "image" }) }
    @Test fun `Claude adds trimmed prefill assistant message`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "Hello")), "Sure, I will ", names = names); val last = result.messages.last(); assertEquals("assistant", last.role); assertEquals("Sure, I will", last.content.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content) }
    @Test fun `Claude converts tool calls to tool use`() { val call = buildJsonObject { put("id", "tc1"); put("function", buildJsonObject { put("name", "search"); put("arguments", "{\"q\":\"cats\"}") }) }; val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "search for cats"), PromptMessage("assistant", JsonPrimitive(""), toolCalls = JsonArray(listOf(call))),), useTools = true, names = names); val use = result.messages.flatMap { it.content.jsonArray }.first { it.jsonObject["type"]?.jsonPrimitive?.content == "tool_use" }.jsonObject; assertEquals("search", use["name"]!!.jsonPrimitive.content); assertEquals("cats", use["input"]!!.jsonObject["q"]!!.jsonPrimitive.content) }
    @Test fun `Claude converts tool response`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "search"), PromptMessage("assistant", JsonPrimitive(""), toolCalls = JsonArray(listOf(buildJsonObject { put("id", "tc1"); put("function", buildJsonObject { put("name", "search"); put("arguments", "{}") }) }))), PromptMessage("tool", JsonPrimitive("Found results"), toolCallId = "tc1")), useTools = true, names = names); val part = result.messages.flatMap { it.content.jsonArray }.first { it.jsonObject["type"]?.jsonPrimitive?.content == "tool_result" }.jsonObject; assertEquals("Found results", part["content"]!!.jsonPrimitive.content) }
    @Test fun `Claude replaces empty text with zero width space`() { val result = PromptConverters.convertClaudeMessages(listOf(PromptMessage("user", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", "") })))), names = names); assertEquals("\u200b", result.messages[0].content.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content) }
    @Test fun `Claude prepends character name in system prompt`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("system", "Greetings", "example_assistant"), msg("user", "Hi")), useSystemPrompt = true, names = names); assertEquals("Bot: Greetings", result.systemPrompt[0]["text"]!!.jsonPrimitive.content) }
    @Test fun `Claude output removes unsupported properties`() { val result = PromptConverters.convertClaudeMessages(listOf(msg("user", "Hello", "Alice")), names = names); assertNull(result.messages[0].name); assertNull(result.messages[0].toolCalls); assertNull(result.messages[0].toolCallId) }

    @Test fun `Gemini extracts leading system messages`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("system", "Be helpful"), msg("system", "Be concise"), msg("user", "Hello")), "gemini-2.0-flash", true, names); assertEquals(listOf("Be helpful", "Be concise"), result.systemInstruction["parts"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content }) }
    @Test fun `Gemini maps assistant to model`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("user", "Hi"), msg("assistant", "Hello")), "gemini-2.0-flash", names = names); assertEquals("model", result.contents[1]["role"]!!.jsonPrimitive.content) }
    @Test fun `Gemini maps system and tool roles to user`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("system", "System"), PromptMessage("tool", JsonPrimitive("Tool result"), toolCallId = "tc1"), msg("user", "Hi")), "gemini-2.0-flash", names = names); assertFalse(result.contents.any { it["role"]!!.jsonPrimitive.content in setOf("system", "tool") }) }
    @Test fun `Gemini merges consecutive roles`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("user", "A"), msg("user", "B"), msg("assistant", "Reply")), "gemini-2.0-flash", names = names); assertEquals(1, result.contents.count { it["role"]!!.jsonPrimitive.content == "user" }) }
    @Test fun `Gemini 37 trailing prefill becomes user`() { assertGeminiTrailingPrefill("gemini-3.7-flash") }
    @Test fun `Gemini 36 trailing prefill becomes user`() { assertGeminiTrailingPrefill("gemini-3.6-flash") }
    @Test fun `Gemini 35 flash lite trailing prefill becomes user`() { assertGeminiTrailingPrefill("gemini-3.5-flash-lite") }
    private fun assertGeminiTrailingPrefill(model: String) { val result = PromptConverters.convertGooglePrompt(listOf(msg("user", "Hi"), msg("assistant", "Prefill")), model, names = names); assertEquals(1, result.contents.size); assertEquals("user", result.contents[0]["role"]!!.jsonPrimitive.content); assertEquals("Hi\n\nPrefill", result.contents[0]["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content) }
    @Test fun `Gemini keeps non-trailing model turns`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("user", "Hi"), msg("assistant", "Hello"), msg("user", "How are you?")), "gemini-3.6-flash", names = names); assertEquals(listOf("user", "model", "user"), result.contents.map { it["role"]!!.jsonPrimitive.content }) }
    @Test fun `Gemini converts image URL to inlineData`() { val image = buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64,/9j/abc") }) }; val result = PromptConverters.convertGooglePrompt(listOf(PromptMessage("user", JsonArray(listOf(image)))), "gemini-2.0-flash", names = names); val inline = result.contents[0]["parts"]!!.jsonArray.first { "inlineData" in it.jsonObject }.jsonObject["inlineData"]!!.jsonObject; assertEquals("image/jpeg", inline["mimeType"]!!.jsonPrimitive.content); assertEquals("/9j/abc", inline["data"]!!.jsonPrimitive.content) }
    @Test fun `Gemini converts tool calls to functionCall`() { val call = buildJsonObject { put("id", "tc1"); put("function", buildJsonObject { put("name", "search"); put("arguments", "{\"q\":\"cats\"}") }) }; val result = PromptConverters.convertGooglePrompt(listOf(msg("user", "search cats"), PromptMessage("assistant", toolCalls = JsonArray(listOf(call)))), "gemini-2.0-flash", names = names); val part = result.contents.flatMap { it["parts"]!!.jsonArray }.first { "functionCall" in it.jsonObject }; assertEquals("search", part.jsonObject["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content) }
    @Test fun `Gemini converts tool response`() { val call = buildJsonObject { put("id", "tc1"); put("function", buildJsonObject { put("name", "search"); put("arguments", "{}") }) }; val result = PromptConverters.convertGooglePrompt(listOf(msg("user", "search"), PromptMessage("assistant", toolCalls = JsonArray(listOf(call))), PromptMessage("tool", JsonPrimitive("Results here"), toolCallId = "tc1")), "gemini-2.0-flash", names = names); val part = result.contents.flatMap { it["parts"]!!.jsonArray }.first { "functionResponse" in it.jsonObject }; assertEquals("search", part.jsonObject["functionResponse"]!!.jsonObject["name"]!!.jsonPrimitive.content) }
    @Test fun `Gemini adds example name to extracted system`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("system", "Greetings", "example_assistant"), msg("user", "Hi")), "gemini-2.0-flash", true, names); assertEquals("Bot: Greetings", result.systemInstruction["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content) }
    @Test fun `Gemini does not extract system when disabled`() { val result = PromptConverters.convertGooglePrompt(listOf(msg("system", "System"), msg("user", "Hi")), "gemini-2.0-flash", false, names); assertTrue(result.systemInstruction["parts"]!!.jsonArray.isEmpty()); assertEquals("user", result.contents[0]["role"]!!.jsonPrimitive.content) }
}
