package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExtensionDocumentStore
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.ScopedVariableRepository
import com.stmini.core.model.VariableCommitResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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
        if (current.revision != baseRevision) return DomainResult.Ok(VariableCommitResult.Conflict(current))
        val root = current.data.root as? JsonObject ?: return DomainResult.Err(DomainError.Validation("invalid_state_root", "State namespace container must be a JSON object"))
        val updated = LinkedHashMap(root)
        updated[namespace] = value
        return variables.write(scope, epoch, baseRevision, RawJsonDocument.fromJsonObject(JsonObject(updated)))
    }

    private fun requireSupportedNamespace(namespace: String) {
        require(namespace == STATE2_NAMESPACE || namespace == STATE3_NAMESPACE) { "Unsupported XiaobaiX state namespace: $namespace" }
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
