package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.serialization.json.*

/** A legacy th_scripts item keeps its original string/object representation. */
data class LegacyTavernScript(val name: String?, val script: String, val raw: RawJsonDocument, val wasString: Boolean)
data class ScriptTreeSnapshot(val trees: List<RawJsonDocument>, val legacy: List<LegacyTavernScript>)
data class ScriptTreeDocumentSnapshot(val document: RawJsonDocument, val revision: Long)

/** The four independent tavern_helper script tree dimensions. */
enum class ScriptDimension(val storageKey: String, val labelZh: String) {
    GLOBAL("global", "全局"),
    CHARACTER("character", "角色"),
    PRESET("preset", "预设"),
    WORLDBOOK("worldbook", "世界书"),
}

/** Identifies one script tree scope: global, or a character/preset/worldbook owned tree. */
data class ScriptScope(val dimension: ScriptDimension, val ownerId: String = "") {
    val normalizedOwnerId: String get() = ownerId.trim()

    fun namespace(defaultCharacterNamespace: String = "character"): String = when (dimension) {
        ScriptDimension.GLOBAL -> "scripts:global"
        ScriptDimension.CHARACTER -> normalizedOwnerId
            .takeIf { it.isNotEmpty() }
            ?.let { "scripts:character:$it" }
            ?: defaultCharacterNamespace
        ScriptDimension.PRESET -> "scripts:preset:${normalizedOwnerId.ifEmpty { "default" }}"
        ScriptDimension.WORLDBOOK -> "scripts:worldbook:${normalizedOwnerId.ifEmpty { "default" }}"
    }

    companion object {
        fun global(): ScriptScope = ScriptScope(ScriptDimension.GLOBAL)
        fun character(id: String): ScriptScope = ScriptScope(ScriptDimension.CHARACTER, id)
        fun preset(id: String): ScriptScope = ScriptScope(ScriptDimension.PRESET, id)
        fun worldbook(id: String): ScriptScope = ScriptScope(ScriptDimension.WORLDBOOK, id)
    }
}

data class ScriptButtonItem(val name: String, val visible: Boolean = true) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("name", name)
        put("visible", visible)
    }
}

data class ScriptButtonConfig(
    val enabled: Boolean = true,
    val buttons: List<ScriptButtonItem> = emptyList(),
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("buttons", JsonArray(buttons.map { it.toJsonObject() }))
    }
}

/**
 * Typed view over one raw script tree item (leaf script or folder) while keeping the original
 * JSON object so unknown fields survive edits and JSON round trips.
 */
data class ScriptEntry(
    val id: String,
    val name: String = "",
    val content: String = "",
    val enabled: Boolean = false,
    val info: String = "",
    val button: ScriptButtonConfig = ScriptButtonConfig(),
    val type: String = "script",
    val children: List<ScriptEntry> = emptyList(),
    val raw: JsonObject? = null,
) {
    val isFolder: Boolean get() = type == "folder"
    val isLeaf: Boolean get() = !isFolder

    fun flattenLeaves(): List<ScriptEntry> =
        if (isFolder) children.flatMap { it.flattenLeaves() } else listOf(this)

    fun toJsonObject(includeButton: Boolean = true, includeData: Boolean = true): JsonObject {
        var base = raw ?: JsonObject(emptyMap())
        base = base
            .withField("type", JsonPrimitive(type))
            .withField("id", JsonPrimitive(id))
            .withField("name", JsonPrimitive(name))
            .withField("enabled", JsonPrimitive(enabled))
        if (isFolder) {
            val childArray = JsonArray(children.map { it.toJsonObject(includeButton, includeData) })
            val field = if (base.containsKey("scripts") || !base.containsKey("value")) "scripts" else "value"
            base = base.withField(field, childArray)
        } else {
            base = base
                .withField("info", JsonPrimitive(info))
                .withField("content", JsonPrimitive(content))
            base = if (includeButton) base.withField("button", button.toJsonObject()) else JsonObject(base - "button")
            if (!includeData) base = JsonObject(base - "data" - "export_with")
        }
        return base
    }

    companion object {
        fun fromJson(element: JsonElement): ScriptEntry? {
            val obj = element as? JsonObject ?: return null
            val type = obj.scriptString("type")?.takeIf { it.isNotBlank() } ?: "script"
            val id = obj.scriptString("id").orEmpty()
            val name = obj.scriptString("name").orEmpty()
            val content = obj.scriptString("content").orEmpty()
            val enabled = obj.scriptBool("enabled") ?: false
            val info = obj.scriptString("info").orEmpty()
            val button = parseButton(obj["button"])
            val children = if (type == "folder") {
                ((obj["scripts"] as? JsonArray) ?: (obj["value"] as? JsonArray))
                    .orEmpty()
                    .mapNotNull { fromJson(it) }
            } else emptyList()
            return ScriptEntry(
                id = id,
                name = name,
                content = content,
                enabled = enabled,
                info = info,
                button = button,
                type = type,
                children = children,
                raw = obj,
            )
        }

        fun parseButton(element: JsonElement?): ScriptButtonConfig {
            val obj = element as? JsonObject ?: return ScriptButtonConfig()
            val enabled = obj.scriptBool("enabled") ?: true
            val buttons = (obj["buttons"] as? JsonArray).orEmpty().mapNotNull { item ->
                val buttonObj = item as? JsonObject ?: return@mapNotNull null
                val name = buttonObj.scriptString("name") ?: return@mapNotNull null
                val visible = buttonObj.scriptBool("visible") ?: true
                ScriptButtonItem(name, visible)
            }
            return ScriptButtonConfig(enabled, buttons)
        }
    }
}

data class ScriptScopeSnapshot(
    val scope: ScriptScope,
    val document: RawJsonDocument,
    val revision: Long,
    val trees: List<RawJsonDocument>,
    val entries: List<ScriptEntry>,
) {
    val scriptCount: Int get() = entries.sumOf { it.flattenLeaves().size }
}

data class ResolvedScript(
    val id: String,
    val name: String,
    val content: String,
    val scope: ScriptScope,
    val button: ScriptButtonConfig = ScriptButtonConfig(),
    val info: String = "",
    val entry: ScriptEntry? = null,
)

data class ResolvedScriptButton(
    val scriptId: String,
    val scriptName: String,
    val name: String,
    val visible: Boolean,
    val eventName: String,
    val scope: ScriptScope,
)

/** Lossless repository for the modern four-dimension tavern_helper namespace and legacy th_scripts namespace. */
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

    suspend fun readTrees(): DomainResult<List<RawJsonDocument>> = extractTrees(readDocument())

    suspend fun replaceTrees(trees: List<RawJsonDocument>, baseRevision: Long): DomainResult<VariableCommitResult> =
        replaceTreesInNamespace(namespace, trees, baseRevision)

    suspend fun patchScript(scriptId: String, fields: RawJsonDocument, baseRevision: Long): DomainResult<VariableCommitResult> =
        patchScriptInNamespace(namespace, scriptId, fields, baseRevision)

    // ---- Four-dimension scoped APIs ----

    suspend fun readScopeDocument(scope: ScriptScope): DomainResult<ScriptTreeDocumentSnapshot> =
        readNamespaceSnapshot(scope.namespace(namespace))

    suspend fun readScopeSnapshot(scope: ScriptScope): DomainResult<ScriptScopeSnapshot> =
        when (val snapshot = readScopeDocument(scope)) {
            is DomainResult.Err -> snapshot
            is DomainResult.Ok -> {
                val trees = extractTreesFromRoot(snapshot.value.document)
                val entries = trees.mapNotNull { ScriptEntry.fromJson(it.root) }
                DomainResult.Ok(ScriptScopeSnapshot(scope, snapshot.value.document, snapshot.value.revision, trees, entries))
            }
        }

    suspend fun readTrees(scope: ScriptScope): DomainResult<List<RawJsonDocument>> = when (val snapshot = readScopeDocument(scope)) {
        is DomainResult.Err -> snapshot
        is DomainResult.Ok -> DomainResult.Ok(extractTreesFromRoot(snapshot.value.document))
    }

    suspend fun replaceTrees(scope: ScriptScope, trees: List<RawJsonDocument>, baseRevision: Long): DomainResult<VariableCommitResult> =
        replaceTreesInNamespace(scope.namespace(namespace), trees, baseRevision)

    suspend fun patchScript(scope: ScriptScope, scriptId: String, fields: RawJsonDocument, baseRevision: Long): DomainResult<VariableCommitResult> =
        patchScriptInNamespace(scope.namespace(namespace), scriptId, fields, baseRevision)

    suspend fun exportScopeJson(
        scope: ScriptScope,
        includeButton: Boolean = true,
        includeData: Boolean = true,
    ): DomainResult<RawJsonDocument> = when (val treesResult = readTrees(scope)) {
        is DomainResult.Err -> treesResult
        is DomainResult.Ok -> {
            val entries = treesResult.value.mapNotNull { ScriptEntry.fromJson(it.root) }
            DomainResult.Ok(encodeScriptJson(entries, includeButton = includeButton, includeData = includeData))
        }
    }

    suspend fun importScopeJson(
        scope: ScriptScope,
        json: RawJsonDocument,
        baseRevision: Long,
    ): DomainResult<VariableCommitResult> {
        val elements = extractRawScriptElements(json.root)
            ?: return DomainResult.Err(DomainError.Validation(
                "invalid_script_tree_json",
                "Expected a JSON array of scripts or an object containing a scripts array",
            ))
        return replaceTrees(scope, elements.map(RawJsonDocument::of), baseRevision)
    }

    suspend fun importCharacterCardScripts(
        characterId: String,
        card: RawJsonDocument,
        baseRevision: Long,
    ): DomainResult<VariableCommitResult> = replaceTrees(ScriptScope.character(characterId), readCard(card).trees, baseRevision)

    suspend fun importEmbeddedScripts(
        scope: ScriptScope,
        document: RawJsonDocument,
        baseRevision: Long,
    ): DomainResult<VariableCommitResult> {
        val trees = extractEmbeddedTrees(document)
        return replaceTrees(scope, trees, baseRevision)
    }

    suspend fun resolveActiveScripts(
        characterId: String? = null,
        presetId: String? = null,
        worldbookIds: List<String> = emptyList(),
        embeddedCharacterTrees: List<RawJsonDocument> = emptyList(),
    ): DomainResult<List<ResolvedScript>> {
        val resolved = mutableListOf<ResolvedScript>()
        val seenIds = mutableSetOf<String>()

        suspend fun appendTrees(scope: ScriptScope, trees: List<RawJsonDocument>): DomainResult.Err? {
            val entries = trees.mapNotNull { ScriptEntry.fromJson(it.root) }
            for (entry in activeLeaves(entries)) {
                val id = entry.id
                if (id.isNotBlank() && !seenIds.add(id)) continue
                resolved += ResolvedScript(
                    id = id,
                    name = entry.name,
                    content = entry.content,
                    scope = scope,
                    button = entry.button,
                    info = entry.info,
                    entry = entry,
                )
            }
            return null
        }

        suspend fun appendScope(scope: ScriptScope, treesOverride: List<RawJsonDocument>? = null): DomainResult.Err? {
            val trees = when {
                treesOverride != null -> treesOverride
                else -> when (val result = readTrees(scope)) {
                    is DomainResult.Err -> return result
                    is DomainResult.Ok -> result.value
                }
            }
            return appendTrees(scope, trees)
        }

        // Deterministic merge order: global -> preset -> character -> worldbooks (first id wins).
        appendScope(ScriptScope.global())?.let { return it }
        if (!presetId.isNullOrBlank()) appendScope(ScriptScope.preset(presetId))?.let { return it }
        if (!characterId.isNullOrBlank()) {
            val scope = ScriptScope.character(characterId)
            val stored = when (val result = readTrees(scope)) {
                is DomainResult.Err -> return result
                is DomainResult.Ok -> result.value
            }
            val effective = if (stored.isNotEmpty()) stored else embeddedCharacterTrees
            if (effective.isNotEmpty()) appendScope(scope, effective)?.let { return it }
        } else if (embeddedCharacterTrees.isNotEmpty()) {
            appendScope(ScriptScope.character("card"), embeddedCharacterTrees)?.let { return it }
        }
        for (worldbookId in worldbookIds.map(String::trim).filter(String::isNotEmpty).distinct()) {
            appendScope(ScriptScope.worldbook(worldbookId))?.let { return it }
        }
        return DomainResult.Ok(resolved)
    }

    suspend fun resolveVisibleButtons(
        characterId: String? = null,
        presetId: String? = null,
        worldbookIds: List<String> = emptyList(),
        embeddedCharacterTrees: List<RawJsonDocument> = emptyList(),
    ): DomainResult<List<ResolvedScriptButton>> = when (
        val active = resolveActiveScripts(characterId, presetId, worldbookIds, embeddedCharacterTrees)
    ) {
        is DomainResult.Err -> active
        is DomainResult.Ok -> DomainResult.Ok(visibleButtonsFromActive(active.value))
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

    private suspend fun extractTrees(documentResult: DomainResult<RawJsonDocument>): DomainResult<List<RawJsonDocument>> =
        when (documentResult) {
            is DomainResult.Err -> documentResult
            is DomainResult.Ok -> DomainResult.Ok(extractTreesFromRoot(documentResult.value))
        }

    private fun extractTreesFromRoot(document: RawJsonDocument): List<RawJsonDocument> {
        val scripts = when (val root = document.root) {
            is JsonObject -> root["scripts"] as? JsonArray
            is JsonArray -> root
            else -> null
        } ?: return emptyList()
        return scripts.map(RawJsonDocument::of)
    }

    private suspend fun replaceTreesInNamespace(
        name: String,
        trees: List<RawJsonDocument>,
        baseRevision: Long,
    ): DomainResult<VariableCommitResult> {
        val current = when (val result = readNamespaceSnapshot(name)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val root = (current.document.root as? JsonObject ?: JsonObject(emptyMap()))
            .withField("scripts", JsonArray(trees.map { it.root }))
        return writeNamespace(name, root, baseRevision)
    }

    private suspend fun patchScriptInNamespace(
        name: String,
        scriptId: String,
        fields: RawJsonDocument,
        baseRevision: Long,
    ): DomainResult<VariableCommitResult> {
        val document = when (val result = readNamespaceSnapshot(name)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value.document
        }
        val root = document.root as? JsonObject ?: JsonObject(emptyMap())
        val scripts = root["scripts"] as? JsonArray
            ?: return DomainResult.Err(DomainError.NotFound("script", scriptId, "Script tree is empty"))
        val changed = patchTreeArray(scripts, scriptId, fields.root)
            ?: return DomainResult.Err(DomainError.NotFound("script", scriptId, "Script not found"))
        return writeNamespace(name, root.withField("scripts", changed), baseRevision)
    }

    private suspend fun writeDocument(document: RawJsonDocument, baseRevision: Long): DomainResult<VariableCommitResult> =
        writeNamespace(namespace, document.root, baseRevision)

    private suspend fun writeNamespace(name: String, document: JsonElement, baseRevision: Long): DomainResult<VariableCommitResult> {
        val current = when (val result = readNamespaceSnapshot(name)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        val expectedRevision = if (baseRevision == Long.MIN_VALUE) current.revision else baseRevision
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

    companion object {
        /** SillyTavern-compatible string hash used by getButtonEvent(buttonName) = scriptId_hash. */
        fun jsStringHash(value: String): Int {
            var hash = 0
            for (ch in value) {
                hash = hash * 31 + ch.code
            }
            return hash
        }

        fun scriptButtonEventName(scriptId: String, buttonName: String): String =
            "${scriptId}_${jsStringHash(buttonName)}"

        fun activeLeaves(entries: List<ScriptEntry>): List<ScriptEntry> = entries.flatMap { entry ->
            if (!entry.enabled) emptyList()
            else if (entry.isFolder) entry.children.flatMap { child -> activeLeaves(listOf(child)) }
            else listOf(entry)
        }

        fun visibleButtonsFromActive(active: List<ResolvedScript>): List<ResolvedScriptButton> = active.flatMap { script ->
            if (!script.button.enabled) emptyList()
            else script.button.buttons
                .filter { it.visible && it.name.isNotBlank() }
                .map { button ->
                    ResolvedScriptButton(
                        scriptId = script.id,
                        scriptName = script.name,
                        name = button.name,
                        visible = button.visible,
                        eventName = scriptButtonEventName(script.id, button.name),
                        scope = script.scope,
                    )
                }
        }

        fun encodeScriptJson(
            entries: List<ScriptEntry>,
            includeButton: Boolean = true,
            includeData: Boolean = true,
        ): RawJsonDocument = RawJsonDocument.of(
            JsonArray(entries.map { it.toJsonObject(includeButton = includeButton, includeData = includeData) }),
        )

        fun decodeScriptJson(element: JsonElement): List<ScriptEntry> = when (element) {
            is JsonArray -> element.mapNotNull { ScriptEntry.fromJson(it) }
            is JsonObject -> when (val scripts = element["scripts"]) {
                is JsonArray -> scripts.mapNotNull { ScriptEntry.fromJson(it) }
                else -> if (element.containsKey("id") || element.containsKey("content") || element.containsKey("type")) {
                    listOfNotNull(ScriptEntry.fromJson(element))
                } else emptyList()
            }
            else -> emptyList()
        }

        fun extractRawScriptElements(element: JsonElement): List<JsonElement>? = when (element) {
            is JsonArray -> element.filterIsInstance<JsonObject>()
            is JsonObject -> when (val scripts = element["scripts"]) {
                is JsonArray -> scripts.filterIsInstance<JsonObject>()
                null -> if (element.containsKey("id") || element.containsKey("content") || element.containsKey("type")) listOf(element) else null
                else -> null
            }
            else -> null
        }

        fun extractEmbeddedTrees(document: RawJsonDocument): List<RawJsonDocument> {
            val root = document.root as? JsonObject ?: return emptyList()
            val data = root["data"] as? JsonObject ?: root
            val explicit = listOfNotNull(
                datasetScripts(data),
                datasetScripts(root),
                (data["extensions"] as? JsonObject)?.let(::datasetScripts),
            ).firstOrNull()
            if (explicit != null && explicit.isNotEmpty()) return explicit.map(RawJsonDocument::of)
            val worldbookTrees = extractWorldbookEntryTrees(root) +
                if (data !== root) extractWorldbookEntryTrees(data) else emptyList()
            if (worldbookTrees.isNotEmpty()) return worldbookTrees.map(RawJsonDocument::of)
            // A bare scripts array at the root is also accepted (e.g. exported script JSON).
            val rootScripts = root["scripts"] as? JsonArray
            return rootScripts?.map(RawJsonDocument::of) ?: emptyList()
        }

        private fun datasetScripts(obj: JsonObject): List<JsonElement>? {
            val th = obj["tavern_helper"] as? JsonObject ?: return null
            val scripts = th["scripts"] as? JsonArray ?: return null
            return scripts.toList()
        }

        private fun extractWorldbookEntryTrees(root: JsonObject): List<JsonElement> {
            val entriesArrays = listOfNotNull(
                root["entries"] as? JsonArray,
                (root["data"] as? JsonObject)?.get("entries") as? JsonArray,
                ((root["data"] as? JsonObject)?.get("character_book") as? JsonObject)?.get("entries") as? JsonArray,
                (root["character_book"] as? JsonObject)?.get("entries") as? JsonArray,
            )
            for (array in entriesArrays) {
                for (element in array) {
                    val entry = element as? JsonObject ?: continue
                    for (ns in listOf(entry["extra"] as? JsonObject, entry["extensions"] as? JsonObject)) {
                        datasetScripts(ns ?: continue)?.let { if (it.isNotEmpty()) return it }
                    }
                    val label = entry.scriptString("comment") ?: entry.scriptString("name") ?: continue
                    if (!label.contains("[script]", ignoreCase = true)) continue
                    val content = entry.scriptString("content")?.trim().orEmpty()
                    if (content.isEmpty()) continue
                    val parsed = runCatching { Json.parseToJsonElement(content) }.getOrNull() ?: continue
                    val elements = extractRawScriptElements(parsed) ?: continue
                    if (elements.isNotEmpty()) return elements
                }
            }
            return emptyList()
        }
    }
}

private fun JsonObject.scriptString(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.scriptBool(name: String): Boolean? = (this[name] as? JsonPrimitive)?.booleanOrNull
