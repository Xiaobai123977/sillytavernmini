package com.stmini.app.di

import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import com.stmini.core.runtime.ScopedVariableRepositoryImpl
import com.stmini.core.runtime.WebViewBridgeImpl
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge

/** Coordinates revocation of runtime-owned state in a deterministic order. */
class RuntimeEpochCoordinator(
    private val bridge: WebViewBridgeImpl,
    private val scopedVariables: ScopedVariableRepositoryImpl,
    private val extensionDocuments: ExtensionDocumentStoreImpl,
    private val contextBridge: XiaobaiContextBridge,
    cleanupHooks: List<suspend (Long) -> Unit> = emptyList(),
) {
    private val hooks = cleanupHooks.toMutableList()

    @Synchronized
    fun registerCleanupHook(hook: suspend (Long) -> Unit): AutoCloseable {
        hooks += hook
        return AutoCloseable { synchronized(this) { hooks.remove(hook) } }
    }

    suspend fun revokeEpoch(epoch: String) = revokeEpoch(
        epoch.toLongOrNull() ?: throw IllegalArgumentException("Runtime epoch must be a numeric scope epoch"),
    )

    suspend fun revokeEpoch(epoch: Long) {
        bridge.revokeEpoch(epoch)
        scopedVariables.revokeEpoch(epoch)
        extensionDocuments.revokeEpoch(epoch)
        contextBridge.revokeEpoch(epoch)
        synchronized(this) { hooks.toList() }.forEach { it(epoch) }
    }
}
