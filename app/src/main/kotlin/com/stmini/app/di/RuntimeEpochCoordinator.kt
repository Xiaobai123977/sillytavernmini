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
    fun registerCleanupHook(hook: suspend (Long) -> Unit) {
        hooks += hook
    }

    suspend fun revokeEpoch(epoch: String) {
        val value = epoch.toLongOrNull() ?: throw IllegalArgumentException("Runtime epoch must be a numeric scope epoch")
        bridge.revokeEpoch(value)
        scopedVariables.revokeEpoch(value)
        // ExtensionDocumentStoreImpl has no epoch-revocation operation. Hooks can clear
        // namespace state owned by an integration that supplies its own document policy.
        contextBridge.revokeEpoch(value)
        hooks.toList().forEach { it(value) }
    }
}
