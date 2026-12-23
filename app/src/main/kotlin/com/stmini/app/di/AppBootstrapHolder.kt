package com.stmini.app.di

import android.content.Context
import com.stmini.app.platform.AndroidKeystoreSecretStore
import com.stmini.app.platform.PersistentSpeechConfigRepository
import com.stmini.app.platform.PersistentAiConfigRepository
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.storage.store.BlobStoreIntegrityException
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

data class SafeBootstrapError(val code: String, val summary: String, val recoveryHint: String) {
    companion object {
        fun from(error: Throwable): SafeBootstrapError {
            val domain = when (error) {
                is com.stmini.app.platform.SecretStoreIntegrityException -> error.domainError
                is BlobStoreIntegrityException -> error.domainError
                else -> null
            }
            val code = domain?.code ?: "bootstrap_integrity_failed"
            return SafeBootstrapError(code, "Secure application data could not be validated", "Keep the existing app data intact and retry. Reinstalling may permanently remove encrypted credentials.")
        }
        fun from(error: DomainError): SafeBootstrapError = SafeBootstrapError(error.code.take(64), "Secure application data could not be validated", "Keep existing app data intact and retry.")
    }
}

sealed interface AppBootstrapState {
    data object Loading : AppBootstrapState
    data class Ready(val container: StminiAppContainer) : AppBootstrapState
    data class Failed(val error: SafeBootstrapError) : AppBootstrapState
}

class AppBootstrapHolder private constructor(
    context: Context?,
    private val testInitializer: (suspend () -> StminiAppContainer)?,
) {
    constructor(context: Context) : this(context, null)
    internal constructor(testInitializer: suspend () -> StminiAppContainer) : this(null, testInitializer)

    private val appContext = context?.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutable = MutableStateFlow<AppBootstrapState>(AppBootstrapState.Loading)
    val bootstrapState: StateFlow<AppBootstrapState> = stateMutable.asStateFlow()

    @Synchronized fun initializeOnce() {
        if (stateMutable.value !is AppBootstrapState.Loading || started) return
        started = true
        scope.launch {
            try {
                if (testInitializer != null) {
                    stateMutable.value = AppBootstrapState.Ready(testInitializer.invoke())
                } else {
                    val context = requireNotNull(appContext)
                    val clock = object : Clock { override fun nowEpochMs() = System.currentTimeMillis() }
                    val blob = RecoverableBlobStore(File(context.filesDir,"storage"),clock)
                    blob.recoverOnStartup()
                    val hasPersistedData = blob.listKeys().any { it in setOf("ai_config_snapshot", "ai_config_initialized", "speech_config_snapshot", "speech_config_initialized") }
                    val coordination = Mutex()
                    val secret = AndroidKeystoreSecretStore(File(context.filesDir,"secrets"), secretTransactionMutex=coordination)
                    secret.initialize(hasPersistedData = hasPersistedData)
                    val aiRepo = PersistentAiConfigRepository(secret,secret,blob,coordination)
                    val speechRepo = PersistentSpeechConfigRepository(secret, secret, blob, coordination)
                    when (val aiRecovered = aiRepo.recoverOnStartup()) {
                        is DomainResult.Err -> stateMutable.value = AppBootstrapState.Failed(SafeBootstrapError.from(aiRecovered.error))
                        is DomainResult.Ok -> when (val speechRecovered = speechRepo.recoverOnStartup()) {
                            is DomainResult.Err -> stateMutable.value = AppBootstrapState.Failed(SafeBootstrapError.from(speechRecovered.error))
                            is DomainResult.Ok -> {
                                secret.cleanupOldAliases()
                                stateMutable.value = AppBootstrapState.Ready(StminiAppContainer(context.filesDir, platformContext=context, secretStoreOverride=secret, blobStoreOverride=blob, aiConfigRepositoryOverride=aiRepo, speechConfigRepositoryOverride=speechRepo))
                            }
                        }
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Error) {
                throw failure
            } catch (failure: Exception) {
                stateMutable.value=AppBootstrapState.Failed(SafeBootstrapError.from(failure))
            }
        }
    }
    private var started = false
}
