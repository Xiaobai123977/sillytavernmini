package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ExtensionFacadeImpl(
    override val bridgePort: WebViewBridgePort,
    private val approvalStore: ExtensionApprovalStore,
    initialPolicy: BridgeSecurityPolicy = BridgeSecurityPolicy.of(),
    initialSettings: RawJsonDocument = RawJsonDocument.empty(),
) : ExtensionFacade {
    private val mutex = Mutex()
    private var settingsRevision = 0L
    private var policyRevision = 0L
    private var policy = initialPolicy
    private var settings = initialSettings
    private val mutableState = MutableStateFlow(ExtensionRuntimeSnapshot(0, policy, settings))
    override val runtimeState: StateFlow<ExtensionRuntimeSnapshot> = mutableState.asStateFlow()
    override val pendingApprovals: StateFlow<List<ExtensionApprovalRequest>> = approvalStore.approvals

    init {
        (bridgePort as? WebViewBridgeImpl)?.let { bridge ->
            bridge.updateSecurityPolicy(initialPolicy)
            bridge.addFrameCountListener { count ->
                mutableState.value = ExtensionRuntimeSnapshot(count, policy, settings)
            }
        }
    }

    override suspend fun updateSettings(patch: FieldPatch): DomainResult<ExtensionRuntimeSnapshot> = updateSettings(patch, null)
    override suspend fun updateSettings(patch: FieldPatch, expectedRevision: Long?): DomainResult<ExtensionRuntimeSnapshot> = mutex.withLock {
        if (expectedRevision != null && expectedRevision != settingsRevision) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_settings", "runtime", setOf("revision"), "Settings revision changed"))
        val applied = patch.applyTo(RevisionedDocument(settingsRevision, settings), "extension_settings", "runtime")
        if (applied is DomainResult.Err) return@withLock applied
        val next = (applied as DomainResult.Ok).value
        settingsRevision = next.revision; settings = next.document
        publish(); DomainResult.Ok(mutableState.value)
    }

    override suspend fun resolveApproval(requestId: String, allow: Boolean, persist: Boolean, expectedRevision: Long): DomainResult<Unit> {
        val result = approvalStore.resolve(requestId, allow, persist, expectedRevision, System.currentTimeMillis())
        return when (result) { is DomainResult.Ok -> DomainResult.Ok(Unit); is DomainResult.Err -> result }
    }

    override suspend fun updateBridgeSecurityPolicy(policy: BridgeSecurityPolicy): DomainResult<BridgeSecurityPolicy> = updateBridgeSecurityPolicy(policy, null)
    override suspend fun updateBridgeSecurityPolicy(policy: BridgeSecurityPolicy, expectedRevision: Long?): DomainResult<BridgeSecurityPolicy> = mutex.withLock {
        if (expectedRevision != null && expectedRevision != policyRevision) return@withLock DomainResult.Err(DomainError.Conflict.of("bridge_policy", "runtime", setOf("revision"), "Bridge policy revision changed"))
        this.policy = policy
        (bridgePort as? WebViewBridgeImpl)?.updateSecurityPolicy(policy)
        policyRevision++
        publish()
        DomainResult.Ok(policy)
    }
    private fun publish() {
        val activeFrames = (bridgePort as? WebViewBridgeImpl)?.activeFrameCount() ?: mutableState.value.activeFrameCount
        mutableState.value = ExtensionRuntimeSnapshot(activeFrames, policy, settings)
    }
}
