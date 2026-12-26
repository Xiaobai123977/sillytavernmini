package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExtensionDocumentStore
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.ScopedVariableRepository
import com.stmini.core.model.VariableCommitResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

data class StateDocumentSnapshot(
    val namespace: String,
    val root: JsonObject?,
    val revision: Long,
)

data class StateAlignmentResult(
    val namespace: String,
    val chatId: String,
    val messageId: String,
    val swipeId: String,
    val aligned: Boolean,
    val restoredFromMessageId: String? = null,
    val restoredFromSwipeId: String? = null,
    val state: JsonObject = JsonObject(emptyMap()),
    val needsRebuild: Boolean = false,
    val diagnostics: List<String> = emptyList(),
)

/** Isolates the two legacy LittleWhiteBox variable namespaces and the state3 namespace. */
class XiaobaiStateService(
    private val documents: ExtensionDocumentStore,
    private val variables: ScopedVariableRepository,
) {
    data class NamespaceSnapshot(val namespace: String, val value: JsonElement?, val revision: Long?, val document: RawJsonDocument?)

    suspend fun readNamespace(extensionId: String, namespace: String, epoch: Long): DomainResult<NamespaceSnapshot> {
        requireSupportedNamespace(namespace)
        return documents.read(extensionId, namespace, epoch).map { doc ->
            NamespaceSnapshot(namespace, doc?.root, null, doc)
        }
    }

    /** Writes one extension namespace through the store's revision check, preserving store-owned siblings. */
    suspend fun writeNamespace(extensionId: String, namespace: String, epoch: Long, baseRevision: Long, value: RawJsonDocument): DomainResult<VariableCommitResult> {
        requireSupportedNamespace(namespace)
        return documents.write(extensionId, namespace, epoch, baseRevision, value)
    }

    suspend fun readState(scope: ScopeKey, epoch: Long, namespace: String): DomainResult<NamespaceSnapshot> {
        requireSupportedNamespace(namespace)
        val read = variables.read(scope, epoch)
        if (read is DomainResult.Err) return read
        val snapshot = (read as DomainResult.Ok).value
        val root = snapshot.data.root as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_state_root", "State namespace container must be a JSON object"))
        return DomainResult.Ok(NamespaceSnapshot(namespace, root[namespace], snapshot.revision, snapshot.data))
    }

    suspend fun writeState(scope: ScopeKey, epoch: Long, namespace: String, value: JsonElement, baseRevision: Long): DomainResult<VariableCommitResult> {
        requireSupportedNamespace(namespace)
        val currentResult = variables.read(scope, epoch)
        if (currentResult is DomainResult.Err) return currentResult
        val current = (currentResult as DomainResult.Ok).value
        val root = current.data.root as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_state_root", "State namespace container must be a JSON object"))
        val updated = LinkedHashMap(root)
        updated[namespace] = value
        return variables.write(scope, epoch, current.revision, RawJsonDocument.fromJsonObject(JsonObject(updated)))
    }

    // ------------------------------------------------- State 2 / State 3 helpers

    suspend fun readStateDocument(scope: ScopeKey, epoch: Long, namespace: String): DomainResult<StateDocumentSnapshot> {
        val snapshot = readState(scope, epoch, namespace)
        if (snapshot is DomainResult.Err) return snapshot
        val value = (snapshot as DomainResult.Ok).value
        val root = value.value as? JsonObject
        return DomainResult.Ok(StateDocumentSnapshot(namespace, root, value.revision ?: 0L))
    }

    suspend fun readState2Document(scope: ScopeKey, epoch: Long): DomainResult<StateDocumentSnapshot> =
        readStateDocument(scope, epoch, STATE2_NAMESPACE)

    suspend fun readState3Document(scope: ScopeKey, epoch: Long): DomainResult<StateDocumentSnapshot> =
        readStateDocument(scope, epoch, STATE3_NAMESPACE)

    suspend fun saveStateDocument(
        scope: ScopeKey,
        epoch: Long,
        namespace: String,
        document: JsonObject,
    ): DomainResult<JsonObject> {
        val write = writeState(scope, epoch, namespace, document, 0L)
        if (write is DomainResult.Err) return write
        return when (val commit = (write as DomainResult.Ok).value) {
            is VariableCommitResult.Committed -> DomainResult.Ok(document)
            is VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of("xiaobai_state", namespace, setOf("revision"), "状态写入冲突"))
            is VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig("expired_epoch", "状态作用域周期已过期"))
        }
    }

    /** Transactional-style read/modify/write of the whole scoped variable root preserving sibling keys. */
    suspend fun updateRoot(scope: ScopeKey, epoch: Long, transform: (JsonObject) -> JsonObject): DomainResult<JsonObject> {
        val currentResult = variables.read(scope, epoch)
        if (currentResult is DomainResult.Err) return currentResult
        val current = (currentResult as DomainResult.Ok).value
        val root = current.data.root as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_state_root", "State namespace container must be a JSON object"))
        val updated = transform(root)
        val write = variables.write(scope, epoch, current.revision, RawJsonDocument.fromJsonObject(updated))
        if (write is DomainResult.Err) return write
        return when (val commit = (write as DomainResult.Ok).value) {
            is VariableCommitResult.Committed -> DomainResult.Ok(updated)
            is VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of("scoped_variables", scope.toString(), setOf("revision"), "作用域变量写入冲突"))
            is VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig("expired_epoch", "作用域变量周期已过期"))
        }
    }

    /** Reads the current state object inside a namespace document; falls back to the document root when flat. */
    suspend fun readActiveState(scope: ScopeKey, epoch: Long, namespace: String): DomainResult<JsonObject?> {
        val doc = readStateDocument(scope, epoch, namespace)
        if (doc is DomainResult.Err) return doc
        val root = (doc as DomainResult.Ok).value.root ?: return DomainResult.Ok(null)
        val state = root["state"] as? JsonObject
        return DomainResult.Ok(state ?: root)
    }

    suspend fun listCheckpoints(scope: ScopeKey, epoch: Long, namespace: String, chatId: String? = null): DomainResult<List<JsonObject>> {
        val doc = readStateDocument(scope, epoch, namespace)
        if (doc is DomainResult.Err) return doc
        val root = (doc as DomainResult.Ok).value.root ?: return DomainResult.Ok(emptyList())
        val array = root["checkpoints"] as? JsonArray ?: return DomainResult.Ok(emptyList())
        val points = array.mapNotNull { it as? JsonObject }
        return DomainResult.Ok(if (chatId.isNullOrBlank()) points else points.filter { primitiveText(it["chatId"]) == chatId })
    }

    suspend fun alignStateToSwipe(
        scope: ScopeKey,
        epoch: Long,
        namespace: String,
        chatId: String,
        messageId: String,
        swipeId: String = "0",
        currentState: JsonObject? = null,
    ): DomainResult<StateAlignmentResult> {
        requireSupportedNamespace(namespace)
        val doc = readStateDocument(scope, epoch, namespace)
        if (doc is DomainResult.Err) return doc
        val snapshot = (doc as DomainResult.Ok).value
        val root = snapshot.root ?: JsonObject(emptyMap())
        val points = (root["checkpoints"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val chatPoints = points.filter { primitiveText(it["chatId"]).isNullOrBlank() || primitiveText(it["chatId"]) == chatId }
        val exact = chatPoints.lastOrNull {
            primitiveText(it["messageId"]) == messageId && (primitiveText(it["swipeId"]) ?: "0") == swipeId
        }
        if (exact != null) {
            val state = exact["state"] as? JsonObject ?: JsonObject(emptyMap())
            val updatedRoot = LinkedHashMap<String, JsonElement>()
            updatedRoot.putAll(root)
            updatedRoot["state"] = state
            updatedRoot["activeMessageId"] = JsonPrimitive(messageId)
            updatedRoot["activeSwipeId"] = JsonPrimitive(swipeId)
            val saved = saveStateDocument(scope, epoch, namespace, JsonObject(updatedRoot))
            if (saved is DomainResult.Err) return saved
            return DomainResult.Ok(
                StateAlignmentResult(
                    namespace = namespace, chatId = chatId, messageId = messageId, swipeId = swipeId,
                    aligned = true, restoredFromMessageId = messageId, restoredFromSwipeId = swipeId,
                    state = state, needsRebuild = false,
                )
            )
        }
        val base = chatPoints.lastOrNull { primitiveText(it["messageId"]) != messageId }
        val baseState = (base?.get("state") as? JsonObject) ?: (root["state"] as? JsonObject) ?: currentState ?: JsonObject(emptyMap())
        return DomainResult.Ok(
            StateAlignmentResult(
                namespace = namespace, chatId = chatId, messageId = messageId, swipeId = swipeId,
                aligned = false,
                restoredFromMessageId = base?.let { primitiveText(it["messageId"]) },
                restoredFromSwipeId = base?.let { primitiveText(it["swipeId"]) ?: "0" },
                state = baseState,
                needsRebuild = true,
                diagnostics = listOf("未找到匹配候选的状态检查点，需从最近检查点重建"),
            )
        )
    }

    suspend fun alignStateAfterDeleteFloors(
        scope: ScopeKey,
        epoch: Long,
        namespace: String,
        chatId: String,
        remainingMessageIds: List<String>,
    ): DomainResult<StateAlignmentResult> {
        requireSupportedNamespace(namespace)
        val doc = readStateDocument(scope, epoch, namespace)
        if (doc is DomainResult.Err) return doc
        val snapshot = (doc as DomainResult.Ok).value
        val root = snapshot.root ?: JsonObject(emptyMap())
        val keep = remainingMessageIds.toSet()
        val points = (root["checkpoints"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        var removed = 0
        val surviving = points.filter { cp ->
            val cpChat = primitiveText(cp["chatId"])
            val cpMessage = primitiveText(cp["messageId"]).orEmpty()
            val keepFlow = (cpChat.isNullOrBlank() || cpChat == chatId) && (cpMessage.isBlank() || cpMessage in keep)
            if (!keepFlow) removed++
            keepFlow
        }
        val latest = surviving.lastOrNull()
        val state = (latest?.get("state") as? JsonObject) ?: (root["state"] as? JsonObject) ?: JsonObject(emptyMap())
        val updatedRoot = LinkedHashMap<String, JsonElement>()
        updatedRoot.putAll(root)
        updatedRoot["checkpoints"] = JsonArray(surviving.map { it })
        updatedRoot["state"] = state
        if (removed > 0) {
            val saved = saveStateDocument(scope, epoch, namespace, JsonObject(updatedRoot))
            if (saved is DomainResult.Err) return saved
        }
        return DomainResult.Ok(
            StateAlignmentResult(
                namespace = namespace, chatId = chatId,
                messageId = primitiveText(latest?.get("messageId")).orEmpty(),
                swipeId = primitiveText(latest?.get("swipeId")) ?: "0",
                aligned = true,
                restoredFromMessageId = latest?.let { primitiveText(it["messageId"]) },
                restoredFromSwipeId = latest?.let { primitiveText(it["swipeId"]) ?: "0" },
                state = state,
                needsRebuild = latest == null,
                diagnostics = if (removed > 0) listOf("已清理 " + removed + " 个已删除楼层的检查点") else emptyList(),
            )
        )
    }

    /** Trims persisted checkpoints for a chat to the newest [limit] entries. */
    suspend fun trimCheckpoints(
        scope: ScopeKey,
        epoch: Long,
        namespace: String,
        chatId: String,
        limit: Int = XiaobaiState2Engine.DEFAULT_MAX_CHECKPOINTS,
    ): DomainResult<Int> {
        val doc = readStateDocument(scope, epoch, namespace)
        if (doc is DomainResult.Err) return doc
        val snapshot = (doc as DomainResult.Ok).value
        val root = snapshot.root ?: return DomainResult.Ok(0)
        val array = root["checkpoints"] as? JsonArray ?: return DomainResult.Ok(0)
        val all = array.mapNotNull { it as? JsonObject }
        val chatEntries = all.filter { primitiveText(it["chatId"]) == chatId }
        val overflow = chatEntries.size - limit.coerceAtLeast(1)
        if (overflow <= 0) return DomainResult.Ok(0)
        val drop = chatEntries.take(overflow).toSet()
        val remaining = all.filterNot { it in drop }
        val updatedRoot = LinkedHashMap<String, JsonElement>()
        updatedRoot.putAll(root)
        updatedRoot["checkpoints"] = JsonArray(remaining)
        val saved = saveStateDocument(scope, epoch, namespace, JsonObject(updatedRoot))
        if (saved is DomainResult.Err) return saved
        return DomainResult.Ok(overflow)
    }

    private fun primitiveText(element: JsonElement?): String? = (element as? JsonPrimitive)?.contentOrNull
    private fun primitiveInt(element: JsonElement?): Int? = (element as? JsonPrimitive)?.intOrNull

    private fun requireSupportedNamespace(namespace: String) {
        require(namespace.isNotBlank()) { "XiaobaiX state namespace cannot be blank" }
    }

    private inline fun <A, B> DomainResult<A>.map(transform: (A) -> B): DomainResult<B> = when (this) {
        is DomainResult.Ok -> DomainResult.Ok(transform(value))
        is DomainResult.Err -> this
    }

    companion object {
        const val STATE2_NAMESPACE = "LittleWhiteBox_state2"
        const val STATE3_NAMESPACE = "lwb-state3"
    }
}
