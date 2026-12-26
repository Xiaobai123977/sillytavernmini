package com.stmini.app.platform

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class PersistentSpeechConfigRepository(
    private val secretStore: SecretStore,
    private val file: AtomicJsonFile,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SpeechConfigRepository {
    private val lock = Mutex()
    private val json = Json { encodeDefaults = true }
    private val state = MutableStateFlow(SpeechConfig.of())
    override val config: StateFlow<SpeechConfig> = state.asStateFlow()

    suspend fun recoverOnStartup(): DomainResult<Unit> = withContext(ioDispatcher) { lock.withLock {
        try {
            val raw = file.read()?.toByteArray()
            if (raw != null) {
                val root = json.parseToJsonElement(raw.decodeToString()).jsonObject
                if (root["schemaVersion"]?.jsonPrimitive?.int != 1) return@withLock integrity("speech_config_schema_invalid")
                val decoded = decode(root)
                state.value = decoded.rebuild(hasApiKey = secretStore.has(decoded.secretRef), hasSttApiKey = secretStore.has(decoded.sttSecretRef))
            } else { state.value = SpeechConfig.of() }
            DomainResult.Ok(Unit)
        } catch (e: CancellationException) { throw e
        } catch (e: Error) { throw e
        } catch (e: Exception) { DomainResult.Err(DomainError.IntegrityFailed("speech_config_recovery_failed", e.message ?: e.cause?.message ?: e.javaClass.simpleName)) }
    } }

    override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> = withContext(ioDispatcher) { lock.withLock {
        try {
            val ref = state.value.secretRef.ifBlank { config.secretRef }
            val sttRef = config.sttSecretRef.ifBlank { state.value.sttSecretRef }
            val next = config.rebuild(
                secretRef = ref,
                hasApiKey = when (secretUpdate) { is SecretUpdate.Set -> true; SecretUpdate.Clear -> false; SecretUpdate.Keep -> secretStore.has(ref) },
                sttSecretRef = sttRef,
                hasSttApiKey = config.hasSttApiKey || secretStore.has(sttRef),
            )
            val effective = when (secretUpdate) { SecretUpdate.Keep -> emptyMap(); SecretUpdate.Clear -> mapOf(ref to null); is SecretUpdate.Set -> mapOf(ref to secretUpdate.secret) }
            commit(next, effective, if (secretUpdate == SecretUpdate.Clear) setOf(ref) else emptySet())
            state.value = next
            DomainResult.Ok(next)
        } catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
        catch (e: Exception) { DomainResult.Err(DomainError.IntegrityFailed("speech_config_save_failed", e.message ?: e.cause?.message ?: e.javaClass.simpleName)) }
    } }

    suspend fun saveSttSecret(secretUpdate: SecretUpdate): DomainResult<SpeechConfig> = withContext(ioDispatcher) { lock.withLock {
        try {
            val current = state.value
            val ref = current.sttSecretRef
            val next = current.rebuild(hasSttApiKey = when (secretUpdate) {
                is SecretUpdate.Set -> true
                SecretUpdate.Clear -> false
                SecretUpdate.Keep -> secretStore.has(ref) || current.hasSttApiKey
            })
            val effective = when (secretUpdate) { SecretUpdate.Keep -> emptyMap(); SecretUpdate.Clear -> mapOf(ref to null); is SecretUpdate.Set -> mapOf(ref to secretUpdate.secret) }
            commit(next, effective, if (secretUpdate == SecretUpdate.Clear) setOf(ref) else emptySet())
            state.value = next
            DomainResult.Ok(next)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { DomainResult.Err(DomainError.IntegrityFailed("speech_stt_secret_save_failed", e.message ?: "STT secret save failed")) }
    } }

    override suspend fun clearEndpoint(): DomainResult<SpeechConfig> {
        val current = state.value
        return saveConfig(current.rebuild(baseUrl = "", hasApiKey = false), SecretUpdate.Clear)
    }

    private suspend fun commit(next: SpeechConfig, updates: Map<String, SecretMaterial?>, deletes: Set<String>) {
        val nextText = encode(next)
        updates.forEach { (ref, value) -> if (value != null) secretStore.put(ref, value) }
        file.write(nextText)
        deletes.forEach { secretStore.delete(it) }
    }

    private fun encode(c: SpeechConfig) = buildJsonObject {
        put("schemaVersion", 1); put("engine", c.engine.name); put("autoSpeak", c.autoSpeak.name); put("voiceBubbles", c.voiceBubbles)
        put("baseUrl", c.baseUrl); put("speechPath", c.speechPath); put("model", c.model); put("voice", c.voice); put("speed", c.speed)
        put("instructions", c.instructions); put("authMode", c.authMode.name); put("secretRef", c.secretRef); put("hasApiKey", c.hasApiKey)
        put("edgeVoice", c.edgeVoice); put("edgePitch", c.edgePitch); put("azureRegion", c.azureRegion)
        put("voiceMap", buildJsonObject { c.voiceMap.forEach { (k, v) -> put(k, v) } })
        put("sttEngine", c.sttEngine.name); put("sttBaseUrl", c.sttBaseUrl); put("sttPath", c.sttPath)
        put("sttModel", c.sttModel); put("sttLanguage", c.sttLanguage); put("sttSecretRef", c.sttSecretRef); put("hasSttApiKey", c.hasSttApiKey)
    }.toString()

    private fun decode(root: JsonObject): SpeechConfig {
        val base = SpeechConfig.of()
        val voiceMap = (root["voiceMap"] as? JsonObject)?.mapNotNull { (k, v) ->
            val value = v.jsonPrimitive.contentOrNull
            if (value != null) k to value else null
        }?.toMap().orEmpty()
        return SpeechConfig.of(
            engine = runCatching { TtsEngineKind.valueOf(root.getValue("engine").jsonPrimitive.content) }.getOrDefault(base.engine),
            autoSpeak = runCatching { AutoSpeakMode.valueOf(root.getValue("autoSpeak").jsonPrimitive.content) }.getOrDefault(base.autoSpeak),
            voiceBubbles = root["voiceBubbles"]?.jsonPrimitive?.booleanOrNull ?: base.voiceBubbles,
            baseUrl = root["baseUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            speechPath = root["speechPath"]?.jsonPrimitive?.contentOrNull ?: base.speechPath,
            model = root["model"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            voice = root["voice"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            speed = root["speed"]?.jsonPrimitive?.doubleOrNull ?: 1.0,
            instructions = root["instructions"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            authMode = runCatching { SpeechAuthMode.valueOf(root.getValue("authMode").jsonPrimitive.content) }.getOrDefault(base.authMode),
            secretRef = root["secretRef"]?.jsonPrimitive?.contentOrNull ?: base.secretRef,
            hasApiKey = root["hasApiKey"]?.jsonPrimitive?.booleanOrNull ?: false,
            edgeVoice = root["edgeVoice"]?.jsonPrimitive?.contentOrNull ?: base.edgeVoice,
            edgePitch = root["edgePitch"]?.jsonPrimitive?.contentOrNull ?: base.edgePitch,
            azureRegion = root["azureRegion"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            voiceMap = voiceMap,
            sttEngine = runCatching { SttEngineKind.valueOf(root["sttEngine"]?.jsonPrimitive?.content.orEmpty()) }.getOrDefault(base.sttEngine),
            sttBaseUrl = root["sttBaseUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            sttPath = root["sttPath"]?.jsonPrimitive?.contentOrNull ?: base.sttPath,
            sttModel = root["sttModel"]?.jsonPrimitive?.contentOrNull ?: base.sttModel,
            sttLanguage = root["sttLanguage"]?.jsonPrimitive?.contentOrNull ?: base.sttLanguage,
            sttSecretRef = root["sttSecretRef"]?.jsonPrimitive?.contentOrNull ?: base.sttSecretRef,
            hasSttApiKey = root["hasSttApiKey"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }
    private fun integrity(code: String): DomainResult.Err = DomainResult.Err(DomainError.IntegrityFailed(code, "Speech configuration integrity validation failed"))
}
