package com.stmini.core.engine.preset

import com.stmini.core.engine.prompt.OpenAiPresetParser
import com.stmini.core.model.DomainResult
import com.stmini.core.model.PresetId
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 精选现代默认预设种子：纯 JVM、零外部文件，100% 兼容 OpenAiPresetParser 与 ReasoningTemplateCatalog。
 * 每个种子都是一份可直接导入的 Chat Completion 预设 JSON，导入是幂等的——绝不覆盖同名用户预设。
 */
data class ModernDefaultPresetSeed(
    val key: String,
    val name: String,
    val description: String,
    val reasoningTemplateId: String,
    val rawJson: RawJsonDocument,
)

object ModernDefaultPresetCatalog {

    private fun promptObj(
        identifier: String,
        name: String,
        content: String,
        role: String = "system",
        marker: Boolean = false,
        injectionPosition: Int = 0,
        injectionDepth: Int = 4,
        enabled: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("identifier", JsonPrimitive(identifier))
        put("name", JsonPrimitive(name))
        put("role", JsonPrimitive(role))
        put("content", JsonPrimitive(content))
        put("system_prompt", JsonPrimitive(identifier == "main"))
        put("marker", JsonPrimitive(marker))
        put("injection_position", JsonPrimitive(injectionPosition))
        put("injection_depth", JsonPrimitive(injectionDepth))
        put("injection_order", JsonPrimitive(100))
        put("forbid_overrides", JsonPrimitive(false))
        put("enabled", JsonPrimitive(enabled))
    }

    private fun marker(identifier: String, name: String, enabled: Boolean = true): JsonObject =
        promptObj(identifier, name, "", marker = true, enabled = enabled)

    private fun order(characterId: String, identifiers: List<Pair<String, Boolean>>): JsonObject = buildJsonObject {
        put("character_id", JsonPrimitive(characterId))
        put(
            "order",
            JsonArray(identifiers.map { (id, enabled) ->
                buildJsonObject {
                    put("identifier", JsonPrimitive(id))
                    put("enabled", JsonPrimitive(enabled))
                }
            }),
        )
    }

    /** 现代顺序：main → worldInfoBefore → charDescription → charPersonality → scenario → personaDescription → worldInfoAfter → chatHistory → jailbreak/postHistory */
    private fun document(
        name: String,
        mainContent: String,
        jailbreakContent: String = "",
        extraPrompts: List<JsonObject> = emptyList(),
        extraOrder: List<Pair<String, Boolean>> = emptyList(),
        legacyMain: String = "",
        legacyJailbreak: String = "",
        wiFormat: String = "",
        scenarioFormat: String = "",
        personalityFormat: String = "",
    ): RawJsonDocument {
        val prompts = mutableListOf(
            promptObj("main", "Main Prompt", mainContent),
            marker("worldInfoBefore", "World Info (before)"),
            promptObj("charDescription", "Char Description", "{{charDescription}}"),
            promptObj("charPersonality", "Char Personality", "{{charPersonality}}"),
            promptObj("scenario", "Scenario", "{{scenario}}"),
            promptObj("personaDescription", "Persona Description", "{{personality}}"),
            marker("worldInfoAfter", "World Info (after)"),
            marker("chatHistory", "Chat History"),
        )
        if (jailbreakContent.isNotEmpty()) {
            prompts += promptObj("jailbreak", "Post-History Instructions", jailbreakContent)
            prompts += promptObj("postHistory", "Post-History (legacy)", jailbreakContent, enabled = false)
        }
        prompts += extraPrompts
        val orderEntries = mutableListOf(
            "main" to true,
            "worldInfoBefore" to true,
            "charDescription" to true,
            "charPersonality" to true,
            "scenario" to true,
            "personaDescription" to true,
            "worldInfoAfter" to true,
            "chatHistory" to true,
        )
        if (jailbreakContent.isNotEmpty()) orderEntries += "jailbreak" to true
        orderEntries += extraOrder
        val root = buildJsonObject {
            put("name", JsonPrimitive(name))
            put("prompts", JsonArray(prompts))
            put("prompt_order", JsonArray(listOf(order("100001", orderEntries), order("100000", orderEntries))))
            if (legacyMain.isNotEmpty()) put("system_prompt", JsonPrimitive(legacyMain))
            if (legacyJailbreak.isNotEmpty()) put("jailbreak_prompt", JsonPrimitive(legacyJailbreak))
            if (wiFormat.isNotEmpty()) put("wi_format", JsonPrimitive(wiFormat))
            if (scenarioFormat.isNotEmpty()) put("scenario_format", JsonPrimitive(scenarioFormat))
            if (personalityFormat.isNotEmpty()) put("personality_format", JsonPrimitive(personalityFormat))
        }
        return RawJsonDocument.of(root)
    }

    val seeds: List<ModernDefaultPresetSeed> by lazy {
        listOf(
            ModernDefaultPresetSeed(
                key = "modern_rp_balanced",
                name = "STmini 现代角色扮演（均衡）",
                description = "现代 Chat Completion 提示词顺序（主提示 → 世界书 → 角色卡 → 用户人设 → 聊天历史 → 后置指令），温度 0.85 / Top-P 0.95 / 上限 2048，均衡适配绝大多数 OpenAI 兼容模型。",
                reasoningTemplateId = "None",
                rawJson = document(
                    name = "STmini 现代角色扮演（均衡）",
                    mainContent = "你是一位出色的互动叙事合作者。以 {{char}} 的身份，用第三人称与 {{user}} 进行沉浸式角色扮演。" +
                        "保持角色性格与世界观一致，描写生动但克制，主动推进情节；不要替 {{user}} 决定言行。" +
                        "每次回复 2-4 段，注重对话与动作、情绪与细节的平衡。",
                    jailbreakContent = "[继续以上角色扮演。保持角色一致性与叙事质量，不要总结或跳出角色。]",
                    legacyMain = "你是一位出色的互动叙事合作者，以 {{char}} 的身份进行沉浸式角色扮演。",
                    legacyJailbreak = "[继续角色扮演]",
                    wiFormat = "[Details of the fictional world the RP is set in:\n{{0:worldInfoBefore}}\n{{0:worldInfoAfter}}]",
                    scenarioFormat = "[Circumstances and context of the interaction: {{scenario}}]",
                    personalityFormat = "[{{personality}}]",
                ),
            ),
            ModernDefaultPresetSeed(
                key = "claude_literary_narrative",
                name = "Claude 深度文学叙事",
                description = "为 Claude 3.7/4 调校的文学化叙事预设：干净的 XML/编辑式系统指引、稳定的主提示结构，便于启用 Anthropic Prompt Caching（cache_control 友好），温度 0.9。",
                reasoningTemplateId = "Claude",
                rawJson = document(
                    name = "Claude 深度文学叙事",
                    mainContent = "<narrative-guidelines>\n" +
                        "你是一位严肃的文学编辑兼小说家，与 {{user}} 共同创作长篇叙事。以 {{char}} 的视角行动与说话。\n" +
                        "- 文风：细腻、有文学质感，多用具体感官细节与潜台词，避免陈词滥调。\n" +
                        "- 结构：先场景后对话；每段聚焦一个动作或情绪转折；段落长度随叙事节奏变化。\n" +
                        "- 约束：不替 {{user}} 发言或行动；不总结剧情；不跳出叙事。\n" +
                        "</narrative-guidelines>",
                    jailbreakContent = "<continuation-instruction>继续叙事。保持既定文风与角色声线，让场景自然推进。</continuation-instruction>",
                    legacyMain = "你是一位严肃的文学编辑兼小说家，与 {{user}} 共同创作长篇叙事。",
                    legacyJailbreak = "<continuation-instruction>继续叙事。</continuation-instruction>",
                ),
            ),
            ModernDefaultPresetSeed(
                key = "reasoning_deepseek_gemini",
                name = "推理思考模型（DeepSeek / Gemini）",
                description = "面向 DeepSeek R1 / Gemini Thinking 等思考模型的推理预设：配合 &lt;think&gt;…&lt;/think&gt; 思考模板，温度 0.7 / 上限 4096，后处理 semi-strict 不与思维链冲突。",
                reasoningTemplateId = "DeepSeek R1",
                rawJson = document(
                    name = "推理思考模型（DeepSeek / Gemini）",
                    mainContent = "你是一个先思考后作答的叙事引擎。\n" +
                        "思考阶段：在内部推演角色动机、场景物理与剧情因果，可自由草稿。\n" +
                        "作答阶段：只输出最终叙事文本本身；不要输出思考过程、提纲或元评论。以 {{char}} 身份行动，不替 {{user}} 决定言行。",
                    jailbreakContent = "[输出最终叙事，不要解释。]",
                    legacyMain = "你是一个先思考后作答的叙事引擎，只输出最终叙事文本。",
                    legacyJailbreak = "[输出最终叙事]",
                ),
            ),
            ModernDefaultPresetSeed(
                key = "clean_assistant_minimal",
                name = "极简通用对话",
                description = "极简系统提示 + 聊天历史的通用对话预设，无冗余角色扮演指令，适合问答、写作助手与工具类用法，温度 0.7。",
                reasoningTemplateId = "None",
                rawJson = document(
                    name = "极简通用对话",
                    mainContent = "你是一个清晰、诚实、有帮助的 AI 助手。回答保持简洁准确；需要展开时给出结构化说明。",
                    jailbreakContent = "",
                    legacyMain = "你是一个清晰、诚实、有帮助的 AI 助手。",
                ),
            ),
        )
    }

    fun seedByKey(key: String): ModernDefaultPresetSeed? = seeds.firstOrNull { it.key == key }

    /** 验证所有种子的 rawJson 都能被 OpenAiPresetParser 干净解析（prompts 与 prompt_order 非空）。 */
    fun verifyAllSeedsParse(): List<String> {
        val failures = mutableListOf<String>()
        for (seed in seeds) {
            try {
                val parsed = OpenAiPresetParser.parse(seed.rawJson)
                if (parsed.prompts.isEmpty()) failures += "${seed.key}: prompts is empty"
                if (parsed.promptOrder.isEmpty()) failures += "${seed.key}: promptOrder is empty"
            } catch (e: Exception) {
                failures += "${seed.key}: ${e.message}"
            }
        }
        return failures
    }

    /**
     * 幂等补种：仅导入名称尚不存在的种子（绝不覆盖同名用户预设）。
     * importPreset 回调返回 DomainResult；单个种子失败不中断其余导入。
     */
    suspend fun seedMissingPresets(
        existingPresetNames: Set<String>,
        importPreset: suspend (name: String, rawJson: RawJsonDocument) -> DomainResult<PresetId>,
    ): List<PresetId> {
        val existing = existingPresetNames.map { it.trim() }.toHashSet()
        val imported = mutableListOf<PresetId>()
        for (seed in seeds) {
            if (seed.name.trim() in existing) continue
            when (val result = importPreset(seed.name, seed.rawJson)) {
                is DomainResult.Ok -> imported += result.value
                is DomainResult.Err -> Unit // 单个失败不中断，也不覆盖任何用户预设
            }
        }
        return imported
    }
}
