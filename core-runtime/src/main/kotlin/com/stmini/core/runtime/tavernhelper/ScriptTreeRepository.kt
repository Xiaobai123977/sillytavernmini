package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.*

/** A legacy th_scripts item keeps its original string/object representation. */
data class LegacyTavernScript(val name: String?, val script: String, val raw: RawJsonDocument, val wasString: Boolean)
data class ScriptTreeSnapshot(val trees: List<RawJsonDocument>, val legacy: List<LegacyTavernScript>)
data class ScriptTreeDocumentSnapshot(val document: RawJsonDocument, val revision: Long)

/** Lossless repository for the modern tavern_helper namespace and legacy th_scripts namespace. */
class ScriptTreeRepository(
    private val store: ExtensionDocumentStore,
    private val extensionId: String = "tavern_helper",
    private val namespace: String = "character",
    private val scopeEpoch: Long = 0L,
) {
    private val revisions = mutableMapOf<String, Long>()

    suspend fun readDocumentWithRevision(): DomainResult<ScriptTreeDocumentSnapshot> = readNamespaceSnapshot(namespace)

    suspend fun readDocument(): DomainResult<RawJsonDocument> = when (val result = readDocumentWithRevision()) {
        is DomainResult.Err -> result
        is DomainResult.Ok -> DomainResult.Ok(result.value.document)
    }

    private suspend fun readNamespaceSnapshot(name: String): DomainResult<ScriptTreeDocumentSnapshot> {
        return when (val result = store.readSnapshot(extensionId, name, scopeEpoch)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                revisions[name] = result.value.revision
                DomainResult.Ok(ScriptTreeDocumentSnapshot(result.value.document ?: RawJsonDocument.empty(), result.value.revision))
            }
        }
    }

    suspend fun readTrees(): DomainResult<List<RawJsonDocument>> {
        val document = when (val result = readDocument()) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val scripts = (document.root as? JsonObject)?.get("scripts") as? JsonArray ?: return DomainResult.Ok(emptyList())
        return DomainResult.Ok(scripts.map { RawJsonDocument.of(it) })
    }

    suspend fun replaceTrees(trees: List<RawJsonDocument>, baseRevision: Long): DomainResult<VariableCommitResult> {
        val document = when (val result = readDocument()) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val root = (document.root as? JsonObject ?: JsonObject(emptyMap())).withField("scripts", JsonArray(trees.map { it.root }))
        return writeDocument(RawJsonDocument.of(root), baseRevision)
    }

    suspend fun patchScript(scriptId: String, fields: RawJsonDocument, baseRevision: Long): DomainResult<VariableCommitResult> {
        val document = when (val result = readDocument()) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val root = document.root as? JsonObject ?: JsonObject(emptyMap())
        val scripts = root["scripts"] as? JsonArray ?: return DomainResult.Err(DomainError.NotFound("script", scriptId, "Script tree is empty"))
        val changed = patchTreeArray(scripts, scriptId, fields.root)
            ?: return DomainResult.Err(DomainError.NotFound("script", scriptId, "Script not found"))
        return writeDocument(RawJsonDocument.of(root.withField("scripts", changed)), baseRevision)
    }

    suspend fun importCard(card: RawJsonDocument, baseRevision: Long = Long.MIN_VALUE): DomainResult<VariableCommitResult> {
        val extension = extensionObject(card)?.get("tavern_helper") as? JsonObject ?: JsonObject(emptyMap())
        return writeDocument(RawJsonDocument.of(extension), baseRevision)
    }

    suspend fun exportCard(card: RawJsonDocument): DomainResult<RawJsonDocument> {
        val current = when (val result = readDocument()) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        return DomainResult.Ok(replaceExtension(card, "tavern_helper", current.root))
    }

    fun readCard(card: RawJsonDocument): ScriptTreeSnapshot {
        val extensions = extensionObject(card) ?: JsonObject(emptyMap())
        val modern = ((extensions["tavern_helper"] as? JsonObject)?.get("scripts") as? JsonArray)
            ?.map(RawJsonDocument::of) ?: emptyList()
        val legacy = (extensions["th_scripts"] as? JsonArray)?.map { element -> decodeLegacy(element) } ?: emptyList()
        return ScriptTreeSnapshot(modern, legacy)
    }

    fun writeCard(
        card: RawJsonDocument,
        modernTrees: List<RawJsonDocument>? = null,
        legacy: List<LegacyTavernScript>? = null,
    ): RawJsonDocument {
        val root = card.root as? JsonObject ?: return card
        val data = (root["data"] as? JsonObject) ?: root
        val extensions = (data["extensions"] as? JsonObject) ?: JsonObject(emptyMap())
        var nextExtensions = extensions
        if (modernTrees != null) {
            val prior = extensions["tavern_helper"] as? JsonObject ?: JsonObject(emptyMap())
            nextExtensions = nextExtensions.withField("tavern_helper", prior.withField("scripts", JsonArray(modernTrees.map { it.root })))
        }
        if (legacy != null) {
            nextExtensions = nextExtensions.withField("th_scripts", JsonArray(legacy.map { if (it.wasString) JsonPrimitive(it.script) else it.raw.root }))
        }
        val nextData = data.withField("extensions", nextExtensions)
        return if (root.containsKey("data")) RawJsonDocument.of(root.withField("data", nextData)) else RawJsonDocument.of(nextData)
    }

    suspend fun importLegacyCard(card: RawJsonDocument, baseRevision: Long = Long.MIN_VALUE): DomainResult<VariableCommitResult> {
        val legacy = readCard(card).legacy
        return writeNamespace("th_scripts", JsonArray(legacy.map { if (it.wasString) JsonPrimitive(it.script) else it.raw.root }), baseRevision)
    }

    suspend fun readLegacy(): DomainResult<List<LegacyTavernScript>> {
        val document = when (val result = readNamespaceSnapshot("th_scripts")) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value.document
        }
        val array = document.root as? JsonArray ?: return DomainResult.Ok(emptyList())
        return DomainResult.Ok(array.map { element -> decodeLegacy(element) })
    }

    suspend fun executeLegacySetvar(
        entry: LegacyTavernScript,
        variables: TavernVariableService,
        scope: TavernVariableScope,
        baseRevision: Long,
    ): DomainResult<VariableCommitResult> {
        var current = when (val result = variables.readSnapshot(scope, scopeEpoch)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value.data
        }
        val commands = Regex("/setvar\\s+key=([^\\s]+)\\s+(.+)", RegexOption.IGNORE_CASE)
            .findAll(entry.script)
        for (match in commands) {
            val path = pathParts(match.groupValues[1])
            current = RawJsonDocument.of(setJsonPath(current.root, path, parseLooseJson(match.groupValues[2])))
        }
        return variables.replaceVariables(scope, scopeEpoch, baseRevision, current)
    }

    private suspend fun writeDocument(document: RawJsonDocument, baseRevision: Long): DomainResult<VariableCommitResult> =
        writeNamespace(namespace, document.root, baseRevision)

    private suspend fun writeNamespace(name: String, document: JsonElement, baseRevision: Long): DomainResult<VariableCommitResult> {
        val current = when (val result = readNamespaceSnapshot(name)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val expectedRevision = if (baseRevision == Long.MIN_VALUE) current.revision else baseRevision
        if (expectedRevision != current.revision) {
            return DomainResult.Err(DomainError.Conflict.of("script_tree", "$extensionId/$name", setOf("baseRevision"), "Script document revision changed"))
        }
        val result = store.write(extensionId, name, scopeEpoch, expectedRevision, RawJsonDocument.of(document))
        if (result is DomainResult.Ok) {
            when (val committed = result.value) {
                is VariableCommitResult.Committed -> revisions[name] = committed.snapshot.revision
                is VariableCommitResult.Conflict -> revisions[name] = committed.current.revision
                is VariableCommitResult.ExpiredEpoch -> Unit
            }
        }
        return result
    }

    private fun extensionObject(card: RawJsonDocument): JsonObject? {
        val root = card.root as? JsonObject ?: return null
        val data = root["data"] as? JsonObject ?: root
        return data["extensions"] as? JsonObject
    }

    private fun replaceExtension(card: RawJsonDocument, name: String, value: JsonElement): RawJsonDocument {
        val root = card.root as? JsonObject ?: return card
        val data = root["data"] as? JsonObject ?: root
        val extensions = (data["extensions"] as? JsonObject ?: JsonObject(emptyMap())).withField(name, value)
        val nextData = data.withField("extensions", extensions)
        return if (root.containsKey("data")) RawJsonDocument.of(root.withField("data", nextData)) else RawJsonDocument.of(nextData)
    }

    private fun patchTreeArray(array: JsonArray, id: String, fields: JsonElement): JsonArray? {
        var found = false
        val result = array.map { element ->
            val obj = element as? JsonObject
            when {
                obj != null && obj["id"]?.jsonPrimitive?.contentOrNull == id -> {
                    found = true
                    deepMerge(obj, fields)
                }
                obj?.get("type")?.jsonPrimitive?.contentOrNull == "folder" -> {
                    val children = (obj["scripts"] as? JsonArray) ?: (obj["value"] as? JsonArray)
                    val changed = children?.let { patchTreeArray(it, id, fields) }
                    if (changed != null) {
                        found = true
                        if (obj.containsKey("scripts")) obj.withField("scripts", changed) else obj.withField("value", changed)
                    } else obj
                }
                else -> obj ?: element
            }
        }
        return if (found) JsonArray(result) else null
    }

    private fun decodeLegacy(element: JsonElement): LegacyTavernScript {
        if (element is JsonPrimitive && element.isString) return LegacyTavernScript(null, element.content, RawJsonDocument.of(element), true)
        val obj = element as? JsonObject ?: JsonObject(mapOf("script" to element))
        return LegacyTavernScript(obj["name"]?.jsonPrimitive?.contentOrNull, obj["script"]?.jsonPrimitive?.contentOrNull ?: "", RawJsonDocument.of(obj), false)
    }
}
