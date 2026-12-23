package com.stmini.app.platform

import com.stmini.core.model.*
import java.util.UUID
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
                if (decoded.hasApiKey && !secretStore.has(decoded.secretRef)) return@withLock integrity("speech_api_key_missing")
                state.value = decoded.copySecret(secretStore.has(decoded.secretRef))
            } else { state.value = SpeechConfig.of() }
            DomainResult.Ok(Unit)
        } catch (e: CancellationException) { throw e
        } catch (e: Error) { throw e
        } catch (e: Exception) { DomainResult.Err(DomainError.IntegrityFailed("speech_config_recovery_failed", e.message ?: e.cause?.message ?: e.javaClass.simpleName)) }
    } }

    override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> = withContext(ioDispatcher) { lock.withLock {
        try {
            val ref = state.value.secretRef.ifBlank { config.secretRef }
            val next = SpeechConfig.of(config.engine, config.autoSpeak, config.voiceBubbles, config.baseUrl, config.speechPath, config.model, config.voice, config.speed, config.instructions, config.authMode, ref, when (secretUpdate) { is SecretUpdate.Set -> true; SecretUpdate.Clear -> false; SecretUpdate.Keep -> secretStore.has(ref) })
            val effective = when (secretUpdate) { SecretUpdate.Keep -> emptyMap(); SecretUpdate.Clear -> mapOf(ref to null); is SecretUpdate.Set -> mapOf(ref to secretUpdate.secret) }
            commit(next, effective, if (secretUpdate == SecretUpdate.Clear) setOf(ref) else emptySet())
            val result = next.copySecret(secretStore.has(ref))
            state.value = result
            DomainResult.Ok(result)
        } catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
        catch (e: Exception) { DomainResult.Err(DomainError.IntegrityFailed("speech_config_save_failed", e.message ?: e.cause?.message ?: e.javaClass.simpleName)) }
    } }

    override suspend fun clearEndpoint(): DomainResult<SpeechConfig> {
        val current = state.value
        return saveConfig(SpeechConfig.of(current.engine, current.autoSpeak, current.voiceBubbles, "", current.speechPath, current.model, current.voice, current.speed, current.instructions, current.authMode, current.secretRef, false), SecretUpdate.Clear)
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
    }.toString()
    private fun decode(root: JsonObject) = SpeechConfig.of(
        TtsEngineKind.valueOf(root.getValue("engine").jsonPrimitive.content), AutoSpeakMode.valueOf(root.getValue("autoSpeak").jsonPrimitive.content),
        root.getValue("voiceBubbles").jsonPrimitive.boolean, root.getValue("baseUrl").jsonPrimitive.content, root.getValue("speechPath").jsonPrimitive.content,
        root.getValue("model").jsonPrimitive.content, root.getValue("voice").jsonPrimitive.content, root.getValue("speed").jsonPrimitive.double,
        root.getValue("instructions").jsonPrimitive.content, SpeechAuthMode.valueOf(root.getValue("authMode").jsonPrimitive.content),
        root.getValue("secretRef").jsonPrimitive.content, root.getValue("hasApiKey").jsonPrimitive.boolean,
    )
    private fun integrity(code: String): DomainResult.Err = DomainResult.Err(DomainError.IntegrityFailed(code, "Speech configuration integrity validation failed"))
    private fun SpeechConfig.copySecret(has: Boolean) = SpeechConfig.of(engine, autoSpeak, voiceBubbles, baseUrl, speechPath, model, voice, speed, instructions, authMode, secretRef, has)
}
