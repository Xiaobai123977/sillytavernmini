package com.stmini.core.engine.prompt

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class OpenAiPresetParserTest {
    @Test fun `parses prompts and preserves unknown prompt and root fields`() {
        val preset = OpenAiPresetParser.parse(RawJsonDocument.fromJsonString("""{"custom_root":{"x":7},"prompts":[{"identifier":"main","content":"hello","mystery":{"a":1},"injection_position":1,"injection_depth":2,"injection_order":9,"role":"user","enabled":false,"marker":true,"forbid_overrides":true}],"prompt_order":[{"character_id":100001,"order":[{"identifier":"main","enabled":true}]}],"wi_format":"{{name}}"}"""))
        assertEquals("hello", preset.prompts.single().content)
        assertEquals(1, preset.prompts.single().raw["injection_position"]!!.jsonPrimitive.int)
        assertNotNull(preset.prompts.single().raw["mystery"])
        assertNotNull(preset.unknownFields["custom_root"])
        assertEquals("main", preset.promptOrder.single().identifier)
        assertTrue(preset.promptOrder.single().enabled)
        assertNotNull(preset.raw["wi_format"])
    }

    @Test fun `selects requested character bucket then SillyTavern defaults`() {
        val source = """{"prompts":[{"identifier":"a"},{"identifier":"b"}],"prompt_order":[{"character_id":100000,"order":[{"identifier":"a","enabled":false}]},{"character_id":42,"order":[{"identifier":"b","enabled":true}]}]}"""
        assertEquals("b", OpenAiPresetParser.parse(RawJsonDocument.fromJsonString(source), "42").promptOrder.single().identifier)
        assertEquals("a", OpenAiPresetParser.parse(RawJsonDocument.fromJsonString("""{"prompts":[{"identifier":"a"}],"prompt_order":[{"character_id":100001,"order":[{"identifier":"a","enabled":true}]}]}""")).promptOrder.single().identifier)
    }

    @Test fun `parses all standard OpenAI preset formatting fields intact`() {
        val preset = OpenAiPresetParser.parse(RawJsonDocument.fromJsonString("""{"prompts":[],"prompt_order":[],"system_prompt":"s","jailbreak_prompt":"j","new_chat_prompt":"n","impersonation_prompt":"i","wi_format":"w","scenario_format":"sc","personality_format":"p"}"""))
        listOf("system_prompt", "jailbreak_prompt", "new_chat_prompt", "impersonation_prompt", "wi_format", "scenario_format", "personality_format").forEach { assertNotNull(preset.raw[it], it) }
    }
}

class PromptManagerTest {
    private fun preset(vararg prompts: String): OpenAiPreset {
        val jsonPrompts = prompts.joinToString(",") { id -> if (id == "chatHistory" || id == "worldInfoBefore" || id == "worldInfoAfter" || id == "dialogueExamples") "{\"identifier\":\"$id\",\"name\":\"$id\",\"content\":\"\",\"role\":\"system\",\"system_prompt\":true,\"marker\":true}" else "{\"identifier\":\"$id\",\"name\":\"$id\",\"content\":\"${id.uppercase()}\",\"role\":\"system\",\"system_prompt\":true,\"marker\":false}" }
        val order = prompts.joinToString(",") { "{\"identifier\":\"$it\",\"enabled\":true}" }
        return OpenAiPresetParser.parse(RawJsonDocument.fromJsonString("""{"prompts":[$jsonPrompts],"prompt_order":[{"character_id":100001,"order":[$order]}]}"""))
    }
    @Test fun `real Default preset keeps jailbreak prompt after the chat history marker`() {
        val candidatePaths = generateSequence(java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .map { it.resolve("sillytavern/default/content/presets/openai/Default.json") }
        val presetPath = candidatePaths.firstOrNull { java.nio.file.Files.isRegularFile(it) }
            ?: error("Could not locate upstream sillytavern Default.json from ${System.getProperty("user.dir")}")
        val preset = OpenAiPresetParser.parse(RawJsonDocument.fromJsonString(java.nio.file.Files.readString(presetPath)))
        val result = PromptManager().assemble(preset, PromptInputs(values = mapOf("jailbreak" to "POST-HISTORY"), chatHistory = listOf(PromptMessage("user", JsonPrimitive("history")))))
        val historyIndex = result.messages.indexOfFirst { it.content.toString().contains("history") }
        val jailbreakIndex = result.messages.indexOfFirst { it.content.toString().contains("POST-HISTORY") }
        assertTrue(historyIndex >= 0, "chat history should appear")
        assertTrue(jailbreakIndex > historyIndex, "jailbreak should follow chat history")
    }
    @Test fun `assembles configured order and omits disabled and empty prompts`() {
        val raw = """{"prompts":[{"identifier":"a","content":"A","system_prompt":true,"role":"system"},{"identifier":"b","content":"B","system_prompt":true,"role":"system"},{"identifier":"empty","content":"","system_prompt":true,"role":"system"}],"prompt_order":[{"character_id":100001,"order":[{"identifier":"b","enabled":true},{"identifier":"a","enabled":false},{"identifier":"empty","enabled":true}]}]}"""
        val result = PromptManager().assemble(OpenAiPresetParser.parse(RawJsonDocument.fromJsonString(raw)))
        assertEquals("B", result.systemPrompt)
        assertEquals(1, result.messages.size)
    }
    @Test fun `in chat injection respects depth and injection order`() {
        val prompts = """{"prompts":[{"identifier":"first","content":"First","role":"system","injection_position":1,"injection_depth":1,"injection_order":20},{"identifier":"second","content":"Second","role":"system","injection_position":1,"injection_depth":1,"injection_order":10},{"identifier":"chatHistory","marker":true,"system_prompt":true}],"prompt_order":[{"character_id":100001,"order":[{"identifier":"first","enabled":true},{"identifier":"second","enabled":true},{"identifier":"chatHistory","enabled":true}]}]}"""
        val history = listOf(PromptMessage("user", JsonPrimitive("old")), PromptMessage("assistant", JsonPrimitive("new")))
        val result = PromptManager().assemble(OpenAiPresetParser.parse(RawJsonDocument.fromJsonString(prompts)), PromptInputs(chatHistory = history))
        val bodies = result.messages.map { it.content.jsonPrimitive.content }
        assertEquals(listOf("old", "Second", "First", "new"), bodies)
    }
    @Test fun `author note supports before and after scenario and in chat depth`() {
        val manager = PromptManager()
        val scenarioPreset = preset("scenario")
        val before = manager.assemble(scenarioPreset, PromptInputs(authorNote = "NOTE", authorNotePosition = 2))
        assertEquals(listOf("NOTE", "SCENARIO"), before.systemPrompt.split("\n\n"))
        val after = manager.assemble(scenarioPreset, PromptInputs(authorNote = "NOTE", authorNotePosition = 0))
        assertEquals(listOf("SCENARIO", "NOTE"), after.systemPrompt.split("\n\n"))
        val chatPreset = preset("chatHistory")
        val chat = manager.assemble(chatPreset, PromptInputs(authorNote = "NOTE", authorNotePosition = 1, authorNoteDepth = 1, chatHistory = listOf(PromptMessage("user", JsonPrimitive("old")), PromptMessage("assistant", JsonPrimitive("new")))))
        assertEquals(listOf("old", "NOTE", "new"), chat.messages.map { it.content.jsonPrimitive.content })
    }
    @Test fun `world info and dialogue examples populate marker positions`() {
        val result = PromptManager().assemble(preset("worldInfoBefore", "charDescription", "worldInfoAfter", "dialogueExamples"), PromptInputs(worldInfoBefore = listOf("Before lore"), worldInfoAfter = listOf("After lore"), dialogueExamples = listOf("Example")))
        assertTrue(result.systemPrompt.contains("Before lore")); assertTrue(result.systemPrompt.contains("After lore")); assertTrue(result.messages.any { it.content.jsonPrimitive.content == "Example" })
    }
    @Test fun `trims oldest history to context budget while keeping fixed prompts`() {
        val manager = PromptManager(TokenCounter { text -> text.length })
        val result = manager.assemble(preset("main", "chatHistory"), PromptInputs(chatHistory = listOf(PromptMessage("user", JsonPrimitive("oldest")), PromptMessage("user", JsonPrimitive("middle")), PromptMessage("user", JsonPrimitive("newest")))), maxContext = 30, maxResponse = 8)
        assertEquals(1, result.trimmedHistoryMessages)
        assertTrue(result.messages.any { it.content.jsonPrimitive.content == "MAIN" })
        assertTrue(result.messages.any { it.content.jsonPrimitive.content == "newest" })
    }
    @Test fun `protected prompt identifiers survive squashing while adjacent unnamed systems merge`() {
        val raw = """{"prompts":[
            {"identifier":"unnamedA","content":"A","role":"system","system_prompt":true},
            {"identifier":"unnamedB","content":"B","role":"system","system_prompt":true},
            {"identifier":"newMainChat","content":"MAIN","role":"system","system_prompt":true},
            {"identifier":"newChat","content":"CHAT","role":"system","system_prompt":true},
            {"identifier":"unnamedC","content":"C","role":"system","system_prompt":true},
            {"identifier":"groupNudge","content":"NUDGE","role":"system","system_prompt":true},
            {"identifier":"unnamedD","content":"D","role":"system","system_prompt":true}
        ],"prompt_order":[{"character_id":100001,"order":[
            {"identifier":"unnamedA","enabled":true},{"identifier":"unnamedB","enabled":true},{"identifier":"newMainChat","enabled":true},
            {"identifier":"newChat","enabled":true},{"identifier":"unnamedC","enabled":true},{"identifier":"groupNudge","enabled":true},{"identifier":"unnamedD","enabled":true}
        ]}]}"""
        val assembled = PromptManager().assemble(OpenAiPresetParser.parse(RawJsonDocument.fromJsonString(raw)))
        val squashed = PromptConverters.squashSystemMessages(assembled.messages)
        assertEquals(setOf("newMainChat", "newChat", "groupNudge"), squashed.mapNotNull { it.extra["identifier"]?.jsonPrimitive?.content }.toSet())
        assertTrue(squashed.any { it.content.jsonPrimitive.content.contains("A") })
        assertTrue(squashed.any { it.content.jsonPrimitive.content.contains("B") })
        assertTrue(squashed.any { it.content.jsonPrimitive.content == "C" })
        assertTrue(squashed.any { it.content.jsonPrimitive.content == "D" })
        assertTrue(squashed.any { it.content.jsonPrimitive.content.contains("A\nB") })
    }

    @Test fun `preserves pinned system and ignores omitted markers`() {
        val raw = """{"prompts":[{"identifier":"pinned","content":"KEEP","role":"system","system_prompt":true,"forbid_overrides":true},{"identifier":"chatHistory","marker":true,"system_prompt":true}],"prompt_order":[{"character_id":100001,"order":[{"identifier":"pinned","enabled":true},{"identifier":"chatHistory","enabled":false}]}]}"""
        val result = PromptManager(TokenCounter { 100 }).assemble(OpenAiPresetParser.parse(RawJsonDocument.fromJsonString(raw)), PromptInputs(chatHistory = listOf(PromptMessage("user", JsonPrimitive("history")))), maxContext = 1)
        assertEquals("KEEP", result.systemPrompt)
        assertFalse(result.messages.any { it.content.jsonPrimitive.content == "history" })
    }
}
