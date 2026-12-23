package com.stmini.app.di

import android.content.Context
import com.stmini.app.platform.PlainFileSecretStore
import com.stmini.app.platform.PersistentSpeechConfigRepository
import com.stmini.app.platform.PersistentAiConfigRepository
import com.stmini.app.platform.AtomicJsonFile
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

data class SafeBootstrapError(val code: String, val summary: String, val recoveryHint: String) {
    companion object {
        fun from(error: Throwable): SafeBootstrapError {
            val domain = when (error) {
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
                    val secret = PlainFileSecretStore(File(context.filesDir, "secrets"))
                    val aiRepo = PersistentAiConfigRepository(secret, AtomicJsonFile(File(context.filesDir, "ai-config.json")))
                    val speechRepo = PersistentSpeechConfigRepository(secret, AtomicJsonFile(File(context.filesDir, "speech-config.json")))
                    val aiRecovered = aiRepo.recoverOnStartup()
                    val speechRecovered = speechRepo.recoverOnStartup()
                    if (aiRecovered is DomainResult.Err) android.util.Log.e("AppBootstrap", "AI configuration could not be restored, using defaults: ${aiRecovered.error.code}")
                    if (speechRecovered is DomainResult.Err) android.util.Log.e("AppBootstrap", "Speech configuration could not be restored, using defaults: ${speechRecovered.error.code}")
                    val container = StminiAppContainer(context.filesDir, platformContext=context, secretStoreOverride=secret, blobStoreOverride=blob, aiConfigRepositoryOverride=aiRepo, speechConfigRepositoryOverride=speechRepo)
                    (container.extensionFacade as? com.stmini.core.runtime.ExtensionFacadeImpl)?.recoverSettings()
                    stateMutable.value = AppBootstrapState.Ready(container)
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
