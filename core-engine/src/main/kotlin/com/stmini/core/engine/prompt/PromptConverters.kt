package com.stmini.core.engine.prompt

import com.stmini.core.model.AnthropicPromptCachingConfig
import com.stmini.core.model.LlmToolDefinition
import com.stmini.core.model.PromptPostProcessingMode
import com.stmini.core.model.ToolChoiceMode
import java.util.UUID
import kotlinx.serialization.json.*

/** A Chat Completions message with structured content and tool metadata preserved. */
data class PromptMessage(
    val role: String,
    val content: JsonElement = JsonPrimitive(""),
    val name: String? = null,
    val toolCalls: JsonArray? = null,
    val toolCallId: String? = null,
    val extra: JsonObject = JsonObject(emptyMap()),
    val attachments: List<com.stmini.core.model.LlmAttachmentPart> = emptyList(),
)

data class PromptNames(
    val charName: String = "",
    val userName: String = "",
    val groupNames: List<String> = emptyList(),
) {
    fun startsWithGroupName(message: String) = groupNames.any { message.startsWith("$it: ") }
}

data class ClaudePrompt(val messages: List<PromptMessage>, val systemPrompt: List<JsonObject>)
data class GooglePrompt(
    val contents: List<JsonObject>,
    val systemInstruction: JsonObject,
    val tools: JsonArray = JsonArray(emptyList()),
    val toolConfig: JsonObject? = null,
) {
    /** Function declarations flattened from [tools] for convenient inspection by callers. */
    val functionDeclarations: List<JsonObject>
        get() = tools.flatMap { entry ->
            ((entry as? JsonObject)?.get("functionDeclarations") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        }
}

object PromptConverters {
    const val PLACEHOLDER = "Let's get started."
    private fun text(value: JsonElement): String = when (value) {
        is JsonPrimitive -> if (value.isString) value.content else value.content
        JsonNull -> ""
        else -> value.toString()
    }
    private fun prefixed(value: String, prefix: String) = if (value.startsWith("$prefix: ")) value else "$prefix: $value"

    /** SillyTavern mergeMessages, including strict, placeholders, single, tool and multimodal handling. */
    fun mergeMessages(input: List<PromptMessage>, names: PromptNames = PromptNames(), strict: Boolean = false,
                      placeholders: Boolean = false, single: Boolean = false, tools: Boolean = false): List<PromptMessage> {
        val mediaPrefix = "__ST_MEDIA_${UUID.randomUUID()}_"
        val mediaTokens = linkedMapOf<String, JsonElement>()
        val converted = input.mapIndexed { messageIndex, original ->
            val message = original.copy()
            var body = if (message.content is JsonArray) {
                message.content.jsonArray.mapIndexedNotNull { partIndex, part ->
                    if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull == "text") text(part["text"] ?: JsonPrimitive(""))
                    else if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull in setOf("image_url", "video_url", "audio_url")) {
                        val token = "${mediaPrefix}${messageIndex}_${partIndex}__"
                        mediaTokens[token] = part
                        token
                    } else null
                }.joinToString("\n\n")
            } else text(message.content)
            if (message.role == "system" && message.name == "example_assistant" && names.charName.isNotEmpty() && !body.startsWith("${names.charName}: ") && !names.startsWithGroupName(body)) body = "${names.charName}: $body"
            if (message.role == "system" && message.name == "example_user" && names.userName.isNotEmpty()) body = prefixed(body, names.userName)
            if (message.name != null && message.role != "system") body = prefixed(body, message.name)
            var role = if (message.role == "tool" && !tools) "user" else message.role
            if (single) {
                if (role == "assistant" && names.charName.isNotEmpty() && !body.startsWith("${names.charName}: ") && !names.startsWithGroupName(body)) body = "${names.charName}: $body"
                if (role == "user" && names.userName.isNotEmpty()) body = prefixed(body, names.userName)
                role = "user"
            }
            message.copy(role = role, content = JsonPrimitive(body), name = null,
                toolCalls = if (tools) message.toolCalls else null, toolCallId = if (tools) message.toolCallId else null)
        }
        val merged = mutableListOf<PromptMessage>()
        for (message in converted) {
            val previous = merged.lastOrNull()
            if (previous != null && previous.role == message.role && text(message.content).isNotEmpty() && message.role != "tool") {
                merged[merged.lastIndex] = previous.copy(content = JsonPrimitive("${text(previous.content)}\n\n${text(message.content)}"))
            } else merged += message
        }
        if (merged.isEmpty()) merged += PromptMessage("user", JsonPrimitive(PLACEHOLDER))
        if (mediaTokens.isNotEmpty()) {
            for (index in merged.indices) {
                val body = text(merged[index].content)
                if (mediaTokens.keys.none(body::contains)) continue
                val parts = body.split("\n\n").map { segment ->
                    mediaTokens[segment] ?: buildJsonObject { put("type", "text"); put("text", segment) }
                }
                merged[index] = merged[index].copy(content = JsonArray(parts))
            }
        }
        if (!strict) return merged
        val strictMessages = merged.mapIndexed { index, message -> if (index > 0 && message.role == "system") message.copy(role = "user") else message }.toMutableList()
        if (placeholders && strictMessages.isNotEmpty()) {
            if (strictMessages[0].role == "system" && (strictMessages.size == 1 || strictMessages[1].role != "user")) strictMessages.add(1, PromptMessage("user", JsonPrimitive(PLACEHOLDER)))
            else if (strictMessages[0].role != "system" && strictMessages[0].role != "user") strictMessages.add(0, PromptMessage("user", JsonPrimitive(PLACEHOLDER)))
        }
        return mergeMessages(strictMessages, names, strict = false, placeholders = placeholders, tools = tools)
    }

    /** Applies SillyTavern prompt post-processing modes (merge / semi-strict / strict / single-user) with tool support. */
    fun postProcessPrompt(input: List<PromptMessage>, mode: PromptPostProcessingMode, names: PromptNames = PromptNames()): List<PromptMessage> = when (mode) {
        PromptPostProcessingMode.NONE -> input
        PromptPostProcessingMode.MERGE -> mergeMessages(input, names, strict = false, placeholders = false, single = false, tools = false)
        PromptPostProcessingMode.MERGE_TOOLS -> mergeMessages(input, names, strict = false, placeholders = false, single = false, tools = true)
        PromptPostProcessingMode.SEMI_STRICT -> mergeMessages(input, names, strict = true, placeholders = false, single = false, tools = false)
        PromptPostProcessingMode.SEMI_STRICT_TOOLS -> mergeMessages(input, names, strict = true, placeholders = false, single = false, tools = true)
        PromptPostProcessingMode.STRICT -> mergeMessages(input, names, strict = true, placeholders = true, single = false, tools = false)
        PromptPostProcessingMode.STRICT_TOOLS -> mergeMessages(input, names, strict = true, placeholders = true, single = false, tools = true)
        PromptPostProcessingMode.SINGLE_USER -> mergeMessages(input, names, strict = true, placeholders = false, single = true, tools = false)
    }
    fun squashSystemMessages(messages: List<PromptMessage>): List<PromptMessage> {
        val excludedIdentifiers = setOf("newMainChat", "newChat", "groupNudge")
        val squashed = mutableListOf<PromptMessage>()
        for (message in messages) {
            val body = text(message.content)
            if (message.role == "system" && body.isEmpty()) continue
            val identifier = message.extra["identifier"]?.jsonPrimitive?.contentOrNull
            val eligible = message.role == "system" && message.name == null && identifier !in excludedIdentifiers
            val previous = squashed.lastOrNull()
            val previousIdentifier = previous?.extra?.get("identifier")?.jsonPrimitive?.contentOrNull
            val previousEligible = previous?.role == "system" && previous.name == null && previousIdentifier !in excludedIdentifiers
            if (eligible && previousEligible) {
                squashed[squashed.lastIndex] = previous.copy(content = JsonPrimitive("${text(previous.content)}\n$body"))
            } else squashed += message
        }
        return squashed
    }

    /** Anthropic Messages API conversion, ported from upstream convertClaudeMessages. */
    fun convertClaudeMessages(input: List<PromptMessage>, prefill: String = "", useSystemPrompt: Boolean = false,
                              useTools: Boolean = false, names: PromptNames = PromptNames(),
                              caching: AnthropicPromptCachingConfig = AnthropicPromptCachingConfig()): ClaudePrompt {
        val messages = input.toMutableList()
        val system = mutableListOf<JsonObject>()
        if (useSystemPrompt) {
            val nonSystemMessages = mutableListOf<PromptMessage>()
            for (m in messages) {
                if (m.role != "system") {
                    nonSystemMessages += m
                    continue
                }
                var body = text(m.content)
                if (m.name == "example_user" && names.userName.isNotEmpty()) body = prefixed(body, names.userName)
                if (m.name == "example_assistant" && names.charName.isNotEmpty() && !names.startsWithGroupName(body)) body = prefixed(body, names.charName)
                system += buildJsonObject { put("type", "text"); put("text", body) }
            }
            messages.clear()
            messages += nonSystemMessages
            if (messages.isEmpty()) messages += PromptMessage("user", JsonPrimitive(PLACEHOLDER))
        }
        val converted = messages.map { m ->
            var role = if (m.role == "tool" || m.role == "system") "user" else m.role
            val parts = mutableListOf<JsonElement>()
            if (m.toolCalls != null && m.role == "assistant") {
                m.toolCalls.forEach { call ->
                    val fn = call.jsonObject["function"]?.jsonObject ?: JsonObject(emptyMap())
                    val args = fn["arguments"] ?: JsonObject(emptyMap())
                    parts += buildJsonObject { put("type", "tool_use"); put("id", call.jsonObject["id"] ?: JsonPrimitive("")); put("name", fn["name"] ?: JsonPrimitive("")); put("input", if (args is JsonPrimitive && args.isString) runCatching { Json.parseToJsonElement(args.content) }.getOrElse { JsonPrimitive(args.content) } else args) }
                }
            } else if (m.role == "tool") {
                parts += buildJsonObject { put("type", "tool_result"); put("tool_use_id", m.toolCallId ?: ""); put("content", m.content) }
            } else if (m.content is JsonArray) {
                m.content.forEach { part ->
                    if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull == "image_url") {
                        val url = part["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()
                        val header = url.substringBefore(',').substringBefore(';')
                        parts += buildJsonObject { put("type", "image"); put("source", buildJsonObject { put("type", "base64"); put("media_type", header.substringAfter("data:", "")); put("data", url.substringAfter(',', "")) }) }
                    } else if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull == "text") {
                        var body = text(part["text"] ?: JsonPrimitive("")); if (m.name != null) body = prefixed(body, m.name)
                        parts += buildJsonObject { put("type", "text"); put("text", body.ifEmpty { "\u200b" }) }
                    } else parts += part
                }
            } else {
                var body = text(m.content)
                if (m.name != null) body = prefixed(body, m.name)
                if (m.role == "system" && m.name == "example_user" && names.userName.isNotEmpty()) body = prefixed(text(m.content), names.userName)
                if (m.role == "system" && m.name == "example_assistant" && names.charName.isNotEmpty()) body = prefixed(text(m.content), names.charName)
                parts += buildJsonObject { put("type", "text"); put("text", body) }
            }
            if (!useTools) parts.replaceAll { part ->
                if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull == "tool_use") buildJsonObject { put("type", "text"); put("text", part["input"].toString()) }
                else if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull == "tool_result") buildJsonObject { put("type", "text"); put("text", part["content"] ?: JsonPrimitive("")) }
                else part
            }
            role to parts
        }.toMutableList()
        var imageIndex = 0
        while (imageIndex < converted.size) {
            val (role, parts) = converted[imageIndex]
            if (role == "assistant") {
                val images = parts.filter { it is JsonObject && it["type"]?.jsonPrimitive?.contentOrNull == "image" }
                if (images.isNotEmpty()) {
                    var nextUser = imageIndex + 1
                    while (nextUser < converted.size && converted[nextUser].first != "user") nextUser++
                    if (nextUser == converted.size) converted.add(nextUser++, "user" to mutableListOf())
                    converted[nextUser].second.addAll(images)
                    parts.removeAll(images.toSet())
                }
            }
            imageIndex++
        }
        if (prefill.isNotEmpty()) converted += "assistant" to mutableListOf(buildJsonObject { put("type", "text"); put("text", prefill.trimEnd()) })
        val merged = mutableListOf<Pair<String, MutableList<JsonElement>>>()
        for ((role, parts) in converted) if (merged.lastOrNull()?.first == role) merged.last().second += parts else merged += role to parts
        val prompt = ClaudePrompt(merged.map { (role, parts) -> PromptMessage(role, JsonArray(parts)) }, system)
        return applyClaudeCaching(prompt, caching)
    }

    private fun attachCacheControl(block: JsonElement, config: AnthropicPromptCachingConfig): JsonElement {
        if (block !is JsonObject) return block
        return JsonObject(block + ("cache_control" to config.cacheControlJson()))
    }

    /** Applies Anthropic ephemeral cache breakpoints (system prompt + history depth), never exceeding 4 total breakpoints. */
    fun applyClaudeCaching(prompt: ClaudePrompt, caching: AnthropicPromptCachingConfig): ClaudePrompt {
        if (!caching.enabled) return prompt
        var used = 0
        val nextSystem = prompt.systemPrompt.toMutableList()
        if (caching.cacheSystemPrompt && nextSystem.isNotEmpty() && used < 4) {
            nextSystem[nextSystem.lastIndex] = attachCacheControl(nextSystem.last(), caching).jsonObject
            used++
        }
        val nextMessages = prompt.messages.toMutableList()
        if (caching.cacheDepth >= 0 && used < 4) {
            var passedPrefill = false
            var depth = 0
            var previousRole = ""
            for (index in nextMessages.indices.reversed()) {
                val message = nextMessages[index]
                if (!passedPrefill && message.role == "assistant") continue
                passedPrefill = true
                if (message.role != previousRole) {
                    if (depth == caching.cacheDepth || depth == caching.cacheDepth + 2) {
                        val content = message.content
                        if (content is JsonArray && content.isNotEmpty() && used < 4) {
                            val last = content.last()
                            if (last is JsonObject) {
                                val updated = attachCacheControl(last, caching).jsonObject
                                nextMessages[index] = message.copy(content = JsonArray(content.dropLast(1) + updated))
                                used++
                            }
                        }
                    }
                    if (depth == caching.cacheDepth + 2) break
                    depth++
                    previousRole = message.role
                }
            }
        }
        return prompt.copy(messages = nextMessages, systemPrompt = nextSystem)
    }

    private fun withoutSchema(parameters: JsonObject): JsonObject =
        if ("\$schema" in parameters) JsonObject(parameters - "\$schema") else parameters

    private fun googleToolConfig(mode: ToolChoiceMode?, name: String?): JsonObject? {
        if (mode == null) return null
        return buildJsonObject {
            put("functionCallingConfig", buildJsonObject {
                when (mode) {
                    ToolChoiceMode.AUTO -> put("mode", "AUTO")
                    ToolChoiceMode.NONE -> put("mode", "NONE")
                    ToolChoiceMode.REQUIRED -> put("mode", "ANY")
                    ToolChoiceMode.NAMED -> {
                        put("mode", "ANY")
                        if (!name.isNullOrBlank()) put("allowedFunctionNames", JsonArray(listOf(JsonPrimitive(name))))
                    }
                }
            })
        }
    }

    private fun googleTools(tools: List<LlmToolDefinition>): JsonArray {
        if (tools.isEmpty()) return JsonArray(emptyList())
        return JsonArray(listOf(buildJsonObject {
            put("functionDeclarations", buildJsonArray {
                tools.forEach { tool ->
                    add(buildJsonObject {
                        put("name", tool.name)
                        if (tool.description.isNotEmpty()) put("description", tool.description)
                        put("parameters", withoutSchema(tool.parameters))
                    })
                }
            })
        }))
    }

    /** Gemini contents conversion for ChatML messages, including tool calls/responses, thoughtSignature, tool declarations and data URL media. */
    fun convertGooglePrompt(input: List<PromptMessage>, model: String, useSystemPrompt: Boolean = false, names: PromptNames = PromptNames(),
                            tools: List<LlmToolDefinition> = emptyList(), toolChoiceMode: ToolChoiceMode? = null,
                            toolChoiceName: String? = null): GooglePrompt {
        val messages = input.toMutableList(); val system = mutableListOf<JsonElement>()
        if (useSystemPrompt) {
            val nonSystemMessages = mutableListOf<PromptMessage>()
            for (m in messages) {
                if (m.role != "system") {
                    nonSystemMessages += m
                    continue
                }
                var body = text(m.content)
                if (m.name == "example_user" && names.userName.isNotEmpty()) body = prefixed(body, names.userName)
                if (m.name == "example_assistant" && names.charName.isNotEmpty() && !names.startsWithGroupName(body)) body = prefixed(body, names.charName)
                system += JsonPrimitive(body)
            }
            messages.clear()
            messages += nonSystemMessages
        }
        val toolNames = mutableMapOf<String, String>()
        val contents = mutableListOf<JsonObject>()
        val noPrefill = Regex("gemini-3\\.[67]-flash|gemini-3\\.5-flash-lite").containsMatchIn(model)
        messages.forEachIndexed { index, m ->
            val role = when (m.role) { "assistant" -> if (noPrefill && index == messages.lastIndex) "user" else "model"; "system", "tool" -> "user"; else -> m.role }
            val parts = mutableListOf<JsonElement>()
            if (m.toolCalls != null) m.toolCalls.forEach { call ->
                val fn = call.jsonObject["function"]?.jsonObject ?: JsonObject(emptyMap()); val id = call.jsonObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty(); val arg = fn["arguments"] ?: JsonObject(emptyMap())
                toolNames[id] = fn["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val parsed = if (arg is JsonPrimitive && arg.isString) runCatching { Json.parseToJsonElement(arg.content) }.getOrElse { arg } else arg
                val signature = call.jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                    ?: m.extra["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                parts += buildJsonObject {
                    put("functionCall", buildJsonObject { put("name", fn["name"] ?: JsonPrimitive("")); put("args", parsed) })
                    if (!signature.isNullOrBlank()) put("thoughtSignature", signature)
                }
            } else if (m.role == "tool" && m.toolCallId != null) {
                val n = toolNames[m.toolCallId] ?: m.name ?: "unknown"
                parts += buildJsonObject { put("functionResponse", buildJsonObject { put("name", n); put("response", buildJsonObject { put("name", n); put("content", m.content) }) }) }
            } else if (m.content is JsonArray) m.content.forEach { part ->
                if (part is JsonObject && part["type"]?.jsonPrimitive?.contentOrNull == "image_url") {
                    val url = part["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (url.startsWith("data:")) parts += buildJsonObject { put("inlineData", buildJsonObject { put("mimeType", url.substringAfter("data:").substringBefore(';')); put("data", url.substringAfter(',', "")) }) }
                } else parts += part
            } else {
                var body = text(m.content); if (m.name != null && m.name != "example_user" && m.name != "example_assistant") body = prefixed(body, m.name)
                if (m.name == "example_user" && names.userName.isNotEmpty()) body = prefixed(body, names.userName)
                if (m.name == "example_assistant" && names.charName.isNotEmpty() && !names.startsWithGroupName(body)) body = prefixed(body, names.charName)
                val signature = m.extra["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                parts += buildJsonObject {
                    put("text", body)
                    if (!signature.isNullOrBlank()) put("thoughtSignature", signature)
                }
            }
            val previous = contents.lastOrNull()
            if (previous != null && previous["role"]?.jsonPrimitive?.content == role) {
                val old = previous["parts"]!!.jsonArray.toMutableList()
                for (part in parts) if (part !is JsonObject || part["text"] == null || old.none { it is JsonObject && it["text"] != null }) old += part
                val firstContent = parts.firstOrNull() as? JsonObject
                if (firstContent?.get("text") != null && old.isNotEmpty()) {
                    val first = old.indexOfFirst { it is JsonObject && it["text"] != null }
                    if (first >= 0) {
                        val obj = old[first].jsonObject
                        val firstText = firstContent["text"]!!.jsonPrimitive.content
                        old[first] = JsonObject(obj + ("text" to JsonPrimitive("${obj["text"]!!.jsonPrimitive.content}\n\n$firstText")))
                    }
                }
                contents[contents.lastIndex] = buildJsonObject { put("role", role); put("parts", JsonArray(old)) }
            } else contents += buildJsonObject { put("role", role); put("parts", JsonArray(parts)) }
        }
        val systemInstruction = buildJsonObject { put("parts", JsonArray(system.map { buildJsonObject { put("text", it) } })) }
        return GooglePrompt(
            contents = contents,
            systemInstruction = systemInstruction,
            tools = googleTools(tools),
            toolConfig = googleToolConfig(toolChoiceMode, toolChoiceName),
        )
    }
}
