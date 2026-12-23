package com.stmini.app.platform

import com.stmini.core.model.SecretMaterial
import com.stmini.core.model.SecretStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive

/** Small atomic JSON file writer for private application state. */
class AtomicJsonFile(private val file: File) {
    fun read(): String? = file.takeIf(File::isFile)?.readText(Charsets.UTF_8)
    fun write(text: String) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temporary).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        try {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** Plain application-private JSON secret storage, with export/import support for future backups. */
class PlainFileSecretStore(directory: File, private val onError: (Throwable) -> Unit = { android.util.Log.e("PlainFileSecretStore", "Secret JSON could not be read", it) }) : SecretStore {
    private val file = AtomicJsonFile(File(directory, "secrets.json"))
    private val mutex = Mutex()
    private val json = Json { prettyPrint = false }
    private var initialized = false
    private val entries = linkedMapOf<String, String>()

    private fun initialize() {
        if (initialized) return
        val raw = file.read()
        if (raw != null) {
            try {
                val parsed = json.parseToJsonElement(raw).jsonObject
                parsed.forEach { (key, value) -> entries[key] = requireNotNull(value.jsonPrimitive.contentOrNull) }
            } catch (failure: Exception) {
                entries.clear()
                onError(failure)
            }
        }
        initialized = true
    }

    private fun persist() = file.write(JsonObject(entries.mapValues { JsonPrimitive(it.value) }).toString())
    override suspend fun get(ref: String): SecretMaterial? = mutex.withLock { initialize(); entries[ref]?.let(SecretMaterial::of) }
    override suspend fun put(ref: String, secret: SecretMaterial) = mutex.withLock {
        require(ref.isNotBlank()); initialize(); entries[ref] = secret.unsafeReveal(); persist()
    }
    override suspend fun delete(ref: String) = mutex.withLock { initialize(); if (entries.remove(ref) != null) persist() }
    override suspend fun has(ref: String): Boolean = mutex.withLock { initialize(); ref in entries }
    suspend fun exportAll(): Map<String, String> = mutex.withLock { initialize(); entries.toMap() }
    suspend fun importAll(entries: Map<String, String>, overwrite: Boolean) = mutex.withLock {
        initialize()
        entries.forEach { (ref, secret) ->
            require(ref.isNotBlank())
            if (overwrite || ref !in this.entries) this.entries[ref] = secret
        }
        persist()
    }
}
