package com.stmini.core.runtime.xiaobaix.tasks

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExtensionDocumentStore
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.VariableCommitResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.UUID

enum class XiaobaiMessageTemplateKind(val wireName: String, val labelZh: String) {
    TAG_BLOCK("tag_block", "标签块"),
    STATUS_BLOCK("status_block", "状态栏"),
    CARD_TEMPLATE("card_template", "卡片模板"),
    FENCED_TEMPLATE("fenced_template", "代码块模板"),
    PLACEHOLDER("placeholder", "变量模板");

    companion object {
        fun parse(raw: String?): XiaobaiMessageTemplateKind {
            val value = raw?.trim()?.lowercase() ?: return TAG_BLOCK
            return values().firstOrNull { it.wireName == value || it.name.lowercase() == value } ?: TAG_BLOCK
        }
    }
}

enum class XiaobaiMessageTemplateScope(val wireName: String, val labelZh: String) {
    USER("user", "用户模板"),
    CHARACTER("character", "角色模板");

    companion object {
        fun parse(raw: String?): XiaobaiMessageTemplateScope {
            val value = raw?.trim()?.lowercase() ?: return USER
            return values().firstOrNull { it.wireName == value || it.name.lowercase() == value } ?: USER
        }
    }
}

data class DetectedMessageTemplate(
    val kind: XiaobaiMessageTemplateKind,
    val tag: String = "",
    val title: String = "",
    val raw: String,
    val body: String,
    val fields: Map<String, String> = emptyMap(),
    val placeholders: List<String> = emptyList(),
    val startIndex: Int = -1,
    val endIndex: Int = -1,
)

data class XiaobaiMessageTemplate(
    val id: String = "",
    val name: String = "",
    val scope: XiaobaiMessageTemplateScope = XiaobaiMessageTemplateScope.USER,
    val ownerId: String = "",
    val kind: XiaobaiMessageTemplateKind = XiaobaiMessageTemplateKind.TAG_BLOCK,
    val content: String = "",
    val defaultFields: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val updatedAtEpochMs: Long = 0L,
) {
    fun normalized(scope: XiaobaiMessageTemplateScope = this.scope, ownerId: String = this.ownerId): XiaobaiMessageTemplate = copy(
        name = name.trim().ifEmpty { "未命名模板" }.take(MAX_TEMPLATE_NAME_CHARS),
        scope = scope,
        ownerId = ownerId.trim().take(MAX_OWNER_CHARS),
        content = content.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS),
        defaultFields = defaultFields.entries.take(MAX_FIELDS).associate { (key, value) ->
            key.trim().take(64) to value.take(MAX_FIELD_VALUE_CHARS)
        },
    )

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("scope", scope.wireName)
        if (ownerId.isNotBlank()) put("ownerId", ownerId)
        put("kind", kind.wireName)
        put("content", content)
        put("enabled", enabled)
        put("updatedAtEpochMs", updatedAtEpochMs)
        put(
            "defaultFields",
            JsonObject(defaultFields.mapValues { (_, value) -> JsonPrimitive(value) }),
        )
    }

    companion object {
        const val MAX_TEMPLATE_NAME_CHARS = 80
        const val MAX_OWNER_CHARS = 160
        const val MAX_FIELDS = 64
        const val MAX_FIELD_VALUE_CHARS = 2_000

        fun parse(element: JsonElement, fallbackId: String, nowMs: Long): XiaobaiMessageTemplate? {
            val obj = element as? JsonObject ?: return null
            val content = obj.text("content") ?: obj.text("template") ?: ""
            if (content.isBlank()) return null
            val fields = LinkedHashMap<String, String>()
            (obj["defaultFields"] as? JsonObject)?.forEach { (key, value) ->
                (value as? JsonPrimitive)?.contentOrNull?.let { fields[key] = it }
            }
            (obj["fields"] as? JsonObject)?.forEach { (key, value) ->
                if (key !in fields) (value as? JsonPrimitive)?.contentOrNull?.let { fields[key] = it }
            }
            return XiaobaiMessageTemplate(
                id = obj.text("id")?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackId,
                name = obj.text("name") ?: obj.text("title") ?: "导入模板",
                scope = XiaobaiMessageTemplateScope.parse(obj.text("scope")),
                ownerId = obj.text("ownerId") ?: "",
                kind = XiaobaiMessageTemplateKind.parse(obj.text("kind")),
                content = content,
                defaultFields = fields,
                enabled = (obj["disabled"] as? JsonPrimitive)?.booleanOrNull?.let { !it }
                    ?: (obj["enabled"] as? JsonPrimitive)?.booleanOrNull
                    ?: true,
                updatedAtEpochMs = obj.text("updatedAtEpochMs")?.toLongOrNull() ?: nowMs,
            ).normalized()
        }
    }
}

data class MessagePreview(
    val plainText: String,
    val excerpt: String,
    val charCount: Int,
    val lineCount: Int,
    val templateCount: Int,
    val templateKinds: List<XiaobaiMessageTemplateKind> = emptyList(),
)

/**
 * Structured message template engine:
 * - detects tagged blocks, status blocks, card templates, fenced/marker templates in messages or cards;
 * - persists custom user/character templates in the xiaobaix_message_templates namespace;
 * - extracts placeholder variables ([[field]] / {{field}} / <<field>>) with ICU4C-safe regexes;
 * - renders isolated previews without mutating the persisted message.
 */
class XiaobaiMessageTemplateEngine(
    private val documents: ExtensionDocumentStore,
    private val extensionId: String = EXTENSION_ID,
    private val scopeEpoch: Long = 0L,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { "tpl-" + UUID.randomUUID().toString().replace("-", "").take(12) },
) {
    suspend fun listTemplates(): DomainResult<List<XiaobaiMessageTemplate>> = when (val root = readRoot()) {
        is DomainResult.Err -> root
        is DomainResult.Ok -> DomainResult.Ok(parseTemplates(root.value.first))
    }

    suspend fun saveTemplate(template: XiaobaiMessageTemplate): DomainResult<XiaobaiMessageTemplate> {
        if (template.scope == XiaobaiMessageTemplateScope.CHARACTER && template.ownerId.trim().isEmpty()) {
            return DomainResult.Err(DomainError.Validation("missing_template_owner", "角色模板必须绑定有效的角色 ID"))
        }
        if (template.content.isBlank()) {
            return DomainResult.Err(DomainError.Validation("empty_template_content", "模板内容不能为空"))
        }
        var saved: XiaobaiMessageTemplate? = null
        val result = updateTemplates { existing ->
            val id = template.id.trim().ifEmpty { idGenerator() }
            val normalized = template.copy(
                id = id,
                updatedAtEpochMs = clock(),
            ).normalized(template.scope, template.ownerId)
            val index = existing.indexOfFirst { it.id == id }
            val next = existing.toMutableList()
            if (index >= 0) {
                next[index] = normalized
            } else {
                if (existing.size >= MAX_TEMPLATES) {
                    return@updateTemplates DomainResult.Err(DomainError.Validation("too_many_templates", "最多保存 " + MAX_TEMPLATES + " 个消息模板"))
                }
                next += normalized
            }
            saved = normalized
            DomainResult.Ok(next.toList())
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> saved?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.Validation("template_save_failed", "模板保存失败"))
        }
    }

    suspend fun deleteTemplate(id: String): DomainResult<Unit> {
        var removed = false
        val result = updateTemplates { existing ->
            val next = existing.filterNot { it.id == id }
            removed = next.size != existing.size
            DomainResult.Ok(next)
        }
        return when (result) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> if (removed) DomainResult.Ok(Unit) else DomainResult.Err(DomainError.NotFound("message_template", id, "未找到消息模板 " + id))
        }
    }

    suspend fun saveDetectedTemplate(
        detected: DetectedMessageTemplate,
        name: String,
        scope: XiaobaiMessageTemplateScope = XiaobaiMessageTemplateScope.USER,
        ownerId: String = "",
    ): DomainResult<XiaobaiMessageTemplate> = saveTemplate(
        XiaobaiMessageTemplate(
            name = name.ifBlank { detected.title.ifBlank { detected.tag.ifBlank { "检测模板" } } },
            scope = scope,
            ownerId = ownerId,
            kind = detected.kind,
            content = detected.raw,
            defaultFields = detected.fields,
            enabled = true,
        ),
    )

    suspend fun exportJson(): DomainResult<String> = when (val templates = listTemplates()) {
        is DomainResult.Err -> templates
        is DomainResult.Ok -> {
            val payload = buildJsonObject {
                put("format", "xiaobaix-message-templates")
                put("version", 1)
                put("exportedAtEpochMs", clock())
                put("templates", JsonArray(templates.value.map { it.toJsonObject() }))
            }
            DomainResult.Ok(prettyJson.encodeToString(JsonElement.serializer(), payload))
        }
    }

    suspend fun importJson(jsonText: String, replace: Boolean = false): DomainResult<List<XiaobaiMessageTemplate>> {
        if (jsonText.isBlank()) return DomainResult.Err(DomainError.Validation("empty_template_json", "模板 JSON 不能为空"))
        val parsedRoot = runCatching { lenientJson.parseToJsonElement(jsonText.trim()) }.getOrElse { failure ->
            return DomainResult.Err(DomainError.Validation("invalid_template_json", "模板 JSON 格式无效：" + (failure.message ?: "parse error")))
        }
        val items: List<JsonElement> = when (parsedRoot) {
            is JsonArray -> parsedRoot
            is JsonObject -> {
                val array = parsedRoot["templates"] as? JsonArray
                    ?: parsedRoot["messageTemplates"] as? JsonArray
                array?.toList() ?: listOf(parsedRoot)
            }
            else -> return DomainResult.Err(DomainError.Validation("invalid_template_json", "模板 JSON 必须是对象或数组"))
        }
        if (items.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_template_import", "没有可导入的消息模板"))
        if (items.size > MAX_TEMPLATES) return DomainResult.Err(DomainError.Validation("too_many_templates", "单次最多导入 " + MAX_TEMPLATES + " 个消息模板"))
        val now = clock()
        val decoded = items.mapIndexedNotNull { index, element ->
            XiaobaiMessageTemplate.parse(element, idGenerator() + "-" + index, now)
        }
        if (decoded.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_template_import", "没有可导入的消息模板"))
        val used = mutableSetOf<String>()
        val imported = decoded.mapIndexed { index, template ->
            var id = template.id.ifBlank { idGenerator() }
            var guard = 0
            while (id in used && guard++ < 8) id = idGenerator()
            if (id in used) {
                var suffix = index
                var candidate = id + "-" + suffix
                while (candidate in used) {
                    suffix += 1
                    candidate = id + "-" + suffix
                }
                id = candidate
            }
            used += id
            template.copy(id = id, updatedAtEpochMs = now).normalized()
        }
        return updateTemplates { existing ->
            if (replace) {
                DomainResult.Ok(imported)
            } else {
                val merged = LinkedHashMap<String, XiaobaiMessageTemplate>()
                existing.forEach { merged[it.id] = it }
                imported.forEach { merged[it.id] = it }
                if (merged.size > MAX_TEMPLATES) {
                    DomainResult.Err(DomainError.Validation("too_many_templates", "合并后超过 " + MAX_TEMPLATES + " 个模板上限"))
                } else {
                    DomainResult.Ok(merged.values.toList())
                }
            }
        }
    }

    fun detectTemplates(text: String): List<DetectedMessageTemplate> = detectTemplatesStatic(text)

    fun detectFromCharacterCard(card: RawJsonDocument): List<DetectedMessageTemplate> = detectFromCharacterCardStatic(card)

    fun extractPlaceholders(content: String): List<String> = extractPlaceholdersStatic(content)

    fun renderPreview(template: String, fields: Map<String, String>, missingPlaceholder: String = ""): String =
        renderPreviewStatic(template, fields, missingPlaceholder)

    fun previewMessage(text: String, maxChars: Int = 160): MessagePreview = previewMessageStatic(text, maxChars)

    private suspend fun readRoot(): DomainResult<Pair<JsonObject, Long>> {
        return when (val result = documents.readSnapshot(extensionId, NAMESPACE, scopeEpoch)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                val root = result.value.document?.root as? JsonObject ?: JsonObject(emptyMap())
                DomainResult.Ok(root to result.value.revision)
            }
        }
    }

    private suspend fun updateTemplates(
        transform: (List<XiaobaiMessageTemplate>) -> DomainResult<List<XiaobaiMessageTemplate>>,
    ): DomainResult<List<XiaobaiMessageTemplate>> {
        var attempts = 0
        var saved: List<XiaobaiMessageTemplate> = emptyList()
        while (attempts < MAX_WRITE_ATTEMPTS) {
            val read = readRoot()
            if (read is DomainResult.Err) return read
            val (root, revision) = (read as DomainResult.Ok).value
            val current = parseTemplates(root)
            val next = transform(current)
            if (next is DomainResult.Err) return next
            val templates = (next as DomainResult.Ok).value
            saved = templates
            val document = buildJsonObject {
                put("version", 1)
                put("templates", JsonArray(templates.map { it.toJsonObject() }))
            }
            val written = documents.write(
                extensionId = extensionId,
                namespace = NAMESPACE,
                scopeEpoch = scopeEpoch,
                baseRevision = revision,
                document = RawJsonDocument.fromJsonObject(document),
            )
            when (written) {
                is DomainResult.Err -> return written
                is DomainResult.Ok -> when (val commit = written.value) {
                    is VariableCommitResult.Committed -> return DomainResult.Ok(saved)
                    is VariableCommitResult.Conflict -> attempts += 1
                    is VariableCommitResult.ExpiredEpoch -> return DomainResult.Err(
                        DomainError.Conflict.of("message_templates", NAMESPACE, setOf("scopeEpoch"), "作用域代次已过期"),
                    )
                }
            }
        }
        return DomainResult.Err(DomainError.Conflict.of("message_templates", NAMESPACE, setOf("revision"), "模板并发更新冲突"))
    }

    private fun parseTemplates(root: JsonObject): List<XiaobaiMessageTemplate> {
        val array = root["templates"] as? JsonArray ?: return emptyList()
        val used = mutableSetOf<String>()
        val now = clock()
        return array.mapIndexedNotNull { index, element ->
            val parsed = XiaobaiMessageTemplate.parse(element, "template-" + (index + 1), now) ?: return@mapIndexedNotNull null
            var id = parsed.id
            var guard = 0
            while (id in used && guard++ < 8) id = id + "-" + index
            if (id in used) id = id + "-" + index + "-" + guard
            used += id
            parsed.copy(id = id).normalized()
        }.take(MAX_TEMPLATES)
    }

    companion object {
        const val EXTENSION_ID = "xiaobaix"
        const val NAMESPACE = "xiaobaix_message_templates"
        const val MAX_TEMPLATE_CONTENT_CHARS = 20_000
        const val MAX_TEMPLATES = 200
        const val MAX_PREVIEW_CHARS = 4_000
        private const val MAX_RENDERED_CHARS = 40_000
        private const val MAX_WRITE_ATTEMPTS = 4
        private const val MAX_DETECTED_TEMPLATES = 24

        private val prettyJson = Json { prettyPrint = true }
        private val lenientJson = Json { ignoreUnknownKeys = true }

        // All regex literals below escape non-quantifier braces/brackets for Android ART ICU4C.
        private val tagBlockRegex = Regex("""\[([^\[\]/\r\n]{1,40})\]([\s\S]{1,4000}?)\[/\1\]""")
        private val statusHtmlRegex = Regex("""<status(?:\s[^>]*)?>([\s\S]{1,4000}?)</status>""", RegexOption.IGNORE_CASE)
        private val templateHtmlRegex = Regex("""<template(?:\s[^>]*)?>([\s\S]{1,8000}?)</template>""", RegexOption.IGNORE_CASE)
        private val fencedRegex = Regex("""```([^\r\n`]{0,24})\r?\n([\s\S]{1,8000}?)```""")
        private val markerRegex = Regex("""<!--\s*template(?::([^\r\n>]{1,60}))?\s*-->([\s\S]{1,8000}?)<!--\s*/template\s*-->""", RegexOption.IGNORE_CASE)
        private val statusLineRegex = Regex("""(?:^|\r?\n)[ \t]*【([^】\r\n]{1,20})】([^\r\n]{1,500})""")
        private val combinedPlaceholderRegex = Regex("""\[\[([^\[\]\r\n]{1,64})\]\]|\{\{([^{}\r\n]{1,64})\}\}|<<([^<>\r\n]{1,64})>>""")
        private val htmlTagRegex = Regex("""<[^>]{1,4000}>""")
        private val multiSpaceRegex = Regex("""[ \t]{2,}""")

        private val STATUS_KEYWORDS = setOf("状态", "状态栏", "属性", "属性面板", "面板", "角色状态", "status", "statusbar", "stat", "stats", "info", "hud", "panel")
        private val FENCE_KINDS = setOf("template", "card", "status", "html", "htm", "xml")

        fun extractPlaceholdersStatic(content: String): List<String> {
            if (content.isBlank()) return emptyList()
            val found = LinkedHashSet<String>()
            combinedPlaceholderRegex.findAll(content.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS)).forEach { match ->
                if (found.size >= 100) return@forEach
                val raw = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return@forEach
                val name = raw.trim().take(64)
                if (name.isNotEmpty()) found += name
            }
            return found.toList()
        }

        fun renderPreviewStatic(template: String, fields: Map<String, String>, missingPlaceholder: String = ""): String {
            if (template.isEmpty()) return ""
            val normalizedFields = fields.entries.associate { (key, value) -> key.trim() to value }
            val lowerFields = fields.entries.associate { (key, value) -> key.trim().lowercase() to value }
            var replaced = 0
            val rendered = combinedPlaceholderRegex.replace(template.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS)) { match ->
                val raw = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: ""
                val key = raw.trim()
                val value = normalizedFields[key] ?: lowerFields[key.lowercase()]
                if (value == null) {
                    replaced += 1
                    missingPlaceholder
                } else {
                    value
                }
            }
            return rendered.take(MAX_RENDERED_CHARS)
        }

        fun detectTemplatesStatic(text: String): List<DetectedMessageTemplate> {
            if (text.isBlank()) return emptyList()
            val bounded = text.take(MAX_PREVIEW_CHARS * 4)
            val detected = mutableListOf<DetectedMessageTemplate>()

            fun add(candidate: DetectedMessageTemplate) {
                if (detected.size >= MAX_DETECTED_TEMPLATES) return
                if (candidate.raw.isBlank()) return
                if (detected.any { it.kind == candidate.kind && it.raw == candidate.raw && it.startIndex == candidate.startIndex }) return
                detected += candidate
            }

            statusHtmlRegex.findAll(bounded).forEach { match ->
                val body = match.groupValues[1]
                val raw = match.value
                add(
                    DetectedMessageTemplate(
                        kind = XiaobaiMessageTemplateKind.STATUS_BLOCK,
                        tag = "status",
                        title = "状态栏",
                        raw = raw,
                        body = body,
                        fields = parseFields(body),
                        placeholders = extractPlaceholdersStatic(raw + "\n" + body),
                        startIndex = match.range.first,
                        endIndex = match.range.last,
                    ),
                )
            }

            templateHtmlRegex.findAll(bounded).forEach { match ->
                val body = match.groupValues[1]
                val raw = match.value
                add(
                    DetectedMessageTemplate(
                        kind = XiaobaiMessageTemplateKind.CARD_TEMPLATE,
                        tag = "template",
                        title = "卡片模板",
                        raw = raw,
                        body = body,
                        fields = parseFields(body),
                        placeholders = extractPlaceholdersStatic(raw + "\n" + body),
                        startIndex = match.range.first,
                        endIndex = match.range.last,
                    ),
                )
            }

            markerRegex.findAll(bounded).forEach { match ->
                val name = match.groupValues[1].trim()
                val body = match.groupValues[2]
                val raw = match.value
                add(
                    DetectedMessageTemplate(
                        kind = if (looksLikeHtmlTemplate(body)) XiaobaiMessageTemplateKind.CARD_TEMPLATE else XiaobaiMessageTemplateKind.TAG_BLOCK,
                        tag = "template",
                        title = name.ifBlank { "标记模板" },
                        raw = raw,
                        body = body,
                        fields = parseFields(body),
                        placeholders = extractPlaceholdersStatic(raw + "\n" + body),
                        startIndex = match.range.first,
                        endIndex = match.range.last,
                    ),
                )
            }

            tagBlockRegex.findAll(bounded).forEach { match ->
                val tag = match.groupValues[1].trim()
                val body = match.groupValues[2]
                val raw = match.value
                if (tag.isNotEmpty()) {
                    val heading = Regex("""^(?:template|模板|card|卡片)(?::(.{1,40}))?$""", RegexOption.IGNORE_CASE).matchEntire(tag)
                    val kind = when {
                        heading != null -> if (looksLikeHtmlTemplate(body)) XiaobaiMessageTemplateKind.CARD_TEMPLATE else XiaobaiMessageTemplateKind.TAG_BLOCK
                        isStatusTag(tag) -> XiaobaiMessageTemplateKind.STATUS_BLOCK
                        else -> XiaobaiMessageTemplateKind.TAG_BLOCK
                    }
                    add(
                        DetectedMessageTemplate(
                            kind = kind,
                            tag = tag,
                            title = tag,
                            raw = raw,
                            body = body,
                            fields = parseFields(body),
                            placeholders = extractPlaceholdersStatic(raw + "\n" + body),
                            startIndex = match.range.first,
                            endIndex = match.range.last,
                        ),
                    )
                }
            }

            fencedRegex.findAll(bounded).forEach { match ->
                val language = match.groupValues[1].trim().lowercase()
                val body = match.groupValues[2]
                val raw = match.value
                val placeholders = extractPlaceholdersStatic(body)
                val fields = parseFields(body)
                val keep = language in FENCE_KINDS ||
                    placeholders.isNotEmpty() ||
                    language in setOf("json", "yaml", "yml") && fields.isNotEmpty() ||
                    language.isEmpty() && (looksLikeHtmlTemplate(body) || body.trimStart().startsWith("{") && fields.isNotEmpty())
                if (keep) {
                    val kind = when {
                        language == "status" || STATUS_KEYWORDS.any { body.lowercase().contains(it) } -> XiaobaiMessageTemplateKind.STATUS_BLOCK
                        looksLikeHtmlTemplate(body) || language in setOf("html", "htm", "xml") -> XiaobaiMessageTemplateKind.CARD_TEMPLATE
                        else -> XiaobaiMessageTemplateKind.FENCED_TEMPLATE
                    }
                    add(
                        DetectedMessageTemplate(
                            kind = kind,
                            tag = language.ifBlank { "fence" },
                            title = if (language.isBlank()) "代码块模板" else language + " 模板",
                            raw = raw,
                            body = body,
                            fields = fields,
                            placeholders = extractPlaceholdersStatic(raw + "\n" + body),
                            startIndex = match.range.first,
                            endIndex = match.range.last,
                        ),
                    )
                }
            }

            statusLineRegex.findAll(bounded).forEach { match ->
                val tag = match.groupValues[1].trim()
                val line = match.groupValues[2].trim()
                val hasSeparator = line.contains(':') || line.contains('：') || line.contains('=')
                if (tag.isNotEmpty() && (isStatusTag(tag) || hasSeparator)) {
                    val raw = match.value.trim()
                    val fields = parseFields(line).ifEmpty { mapOf(tag to line) }
                    add(
                        DetectedMessageTemplate(
                            kind = if (isStatusTag(tag)) XiaobaiMessageTemplateKind.STATUS_BLOCK else XiaobaiMessageTemplateKind.TAG_BLOCK,
                            tag = tag,
                            title = tag,
                            raw = raw,
                            body = line,
                            fields = fields,
                            placeholders = extractPlaceholdersStatic(raw),
                            startIndex = match.range.first,
                            endIndex = match.range.last,
                        ),
                    )
                }
            }

            if (detected.isEmpty()) {
                val placeholders = extractPlaceholdersStatic(bounded)
                if (placeholders.isNotEmpty()) {
                    add(
                        DetectedMessageTemplate(
                            kind = XiaobaiMessageTemplateKind.PLACEHOLDER,
                            tag = "placeholder",
                            title = "变量模板",
                            raw = bounded.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS),
                            body = bounded.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS),
                            fields = emptyMap(),
                            placeholders = placeholders,
                            startIndex = 0,
                            endIndex = bounded.lastIndex,
                        ),
                    )
                }
            }

            return detected.sortedWith(compareBy({ it.startIndex }, { it.kind.ordinal })).take(MAX_DETECTED_TEMPLATES)
        }

        fun detectFromCharacterCardStatic(card: RawJsonDocument): List<DetectedMessageTemplate> {
            val root = card.root as? JsonObject ?: return emptyList()
            val data = root["data"] as? JsonObject ?: root
            val detected = mutableListOf<DetectedMessageTemplate>()
            val extensions = (data["extensions"] as? JsonObject) ?: (root["extensions"] as? JsonObject)
            val embedded = extensions?.get("xiaobaix-template") as? JsonObject
                ?: extensions?.get("xiaobaix_template") as? JsonObject
            if (embedded != null) {
                val content = embedded.text("template") ?: embedded.text("content") ?: ""
                if (content.isNotBlank()) {
                    val fields = LinkedHashMap<String, String>()
                    (embedded["defaultFields"] as? JsonObject)?.forEach { (key, value) ->
                        (value as? JsonPrimitive)?.contentOrNull?.let { fields[key] = it }
                    }
                    val kind = when {
                        looksLikeHtmlTemplate(content) -> XiaobaiMessageTemplateKind.CARD_TEMPLATE
                        extractPlaceholdersStatic(content).isNotEmpty() -> XiaobaiMessageTemplateKind.PLACEHOLDER
                        else -> XiaobaiMessageTemplateKind.TAG_BLOCK
                    }
                    detected += DetectedMessageTemplate(
                        kind = kind,
                        tag = "xiaobaix-template",
                        title = "角色卡模板",
                        raw = content.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS),
                        body = content.take(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS),
                        fields = fields + parseFields(content),
                        placeholders = extractPlaceholdersStatic(content),
                    )
                }
            }
            val candidateFields = listOf(
                "first_mes" to "开场白",
                "description" to "角色描述",
                "scenario" to "场景",
                "mes_example" to "示例对话",
                "system_prompt" to "系统提示",
            )
            for ((key, label) in candidateFields) {
                val value = data.text(key) ?: root.text(key) ?: continue
                if (value.isBlank()) continue
                for (item in detectTemplatesStatic(value).take(4)) {
                    if (detected.size >= MAX_DETECTED_TEMPLATES) break
                    detected += item.copy(title = label + (if (item.title.isNotBlank()) " · " + item.title else ""))
                }
            }
            return detected.distinctBy { Triple(it.kind, it.title, it.raw) }.take(MAX_DETECTED_TEMPLATES)
        }

        fun previewMessageStatic(text: String, maxChars: Int = 160): MessagePreview {
            val safeLimit = maxChars.coerceIn(16, MAX_PREVIEW_CHARS)
            val bounded = text.take(MAX_PREVIEW_CHARS)
            var plain = htmlTagRegex.replace(bounded, " ")
            plain = plain
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&")
                .replace("**", "")
                .replace("__", "")
                .replace("~~", "")
                .replace("\r\n", "\n")
                .replace("\r", "\n")
            plain = multiSpaceRegex.replace(plain, " ")
            val lines = plain.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val normalized = lines.joinToString("\n").take(MAX_PREVIEW_CHARS)
            val excerpt = if (normalized.length <= safeLimit) {
                normalized
            } else {
                normalized.take(safeLimit - 1).trimEnd() + "…"
            }
            val detected = detectTemplatesStatic(bounded)
            return MessagePreview(
                plainText = normalized,
                excerpt = excerpt,
                charCount = normalized.length,
                lineCount = lines.size,
                templateCount = detected.size,
                templateKinds = detected.map { it.kind }.distinct(),
            )
        }

        private fun isStatusTag(tag: String): Boolean {
            val lower = tag.trim().lowercase()
            return lower in STATUS_KEYWORDS || STATUS_KEYWORDS.any { lower.contains(it) }
        }

        private fun looksLikeHtmlTemplate(content: String): Boolean {
            val lower = content.lowercase()
            return lower.contains("<html") || lower.contains("<!doctype") || lower.contains("<script") ||
                lower.contains("<template") || lower.contains("<div") || lower.contains("<style")
        }

        private fun parseFields(content: String): Map<String, String> {
            val fields = LinkedHashMap<String, String>()
            val trimmed = content.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val parsed = runCatching { lenientJson.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
                if (parsed != null) {
                    parsed.forEach { (key, value) ->
                        if (fields.size >= 64) return@forEach
                        val text = when (value) {
                            is JsonPrimitive -> value.contentOrNull
                            else -> value.toString()
                        }
                        if (text != null) fields[key.trim()] = text.take(2_000)
                    }
                    if (fields.isNotEmpty()) return fields
                }
            }
            for (line in content.lines()) {
                if (fields.size >= 64) break
                val clean = line.trim().trimStart('-', '*', ' ').trim()
                if (clean.isEmpty()) continue
                val colon = clean.indexOfFirst { it == ':' || it == '：' }
                val equals = clean.indexOf('=')
                val splitIndex = when {
                    colon >= 0 && equals >= 0 -> minOf(colon, equals)
                    colon >= 0 -> colon
                    equals >= 0 -> equals
                    else -> -1
                }
                if (splitIndex <= 0) continue
                val key = clean.substring(0, splitIndex).trim().take(64)
                val value = clean.substring(splitIndex + 1).trim().trim('"', '\'').take(2_000)
                if (key.isNotEmpty() && value.isNotEmpty()) fields[key] = value
            }
            return fields
        }
    }
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
