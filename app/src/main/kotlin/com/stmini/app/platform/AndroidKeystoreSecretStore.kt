package com.stmini.app.platform

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.stmini.core.model.DomainError
import com.stmini.core.model.SecretMaterial
import com.stmini.core.model.SecretStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

interface SecretCipher {
    fun encrypt(aliasVersion: Int, iv: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray
    fun decrypt(aliasVersion: Int, iv: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray
    fun createKey(aliasVersion: Int)
    fun deleteKey(aliasVersion: Int)
}

class AndroidKeystoreCipher : SecretCipher {
    private val store: KeyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun alias(version: Int) = "stmini_secret_v$version"

    override fun createKey(aliasVersion: Int) {
        val keyStore = store
        if (keyStore.containsAlias(alias(aliasVersion))) return
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias(aliasVersion),
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(false)
                    .build(),
            )
        }.generateKey()
    }

    override fun encrypt(aliasVersion: Int, iv: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, store.getKey(alias(aliasVersion), null), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    override fun decrypt(aliasVersion: Int, iv: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store.getKey(alias(aliasVersion), null), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    override fun deleteKey(aliasVersion: Int) {
        store.deleteEntry(alias(aliasVersion))
    }
}

interface TransactionalSecretBackupStore {
    suspend fun <T> inSecretTransaction(block: suspend () -> T): T
    suspend fun writeEncryptedBackup(txId: String, refsToBackup: Set<String>)
    suspend fun restoreEncryptedBackup(txId: String): Map<String, SecretMaterial?>
    suspend fun deleteEncryptedBackup(txId: String)
    suspend fun listBackupIds(prefix: String? = null): Set<String>
}

class SecretStoreIntegrityException(val domainError: DomainError.IntegrityFailed) : Exception(domainError.code)

private val BACKUP_TX_ID_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$")

fun isValidBackupTxId(txId: String): Boolean = BACKUP_TX_ID_PATTERN.matches(txId)

class AndroidKeystoreSecretStore(
    private val directory: File,
    private val cipher: SecretCipher = AndroidKeystoreCipher(),
    val secretTransactionMutex: Mutex = Mutex(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val moveRotationFile: (java.nio.file.Path, java.nio.file.Path) -> Unit = { source, target ->
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
) : SecretStore, TransactionalSecretBackupStore {
    private val file = File(directory, "keystore_secrets.enc")
    private val initializedMarker = File(directory, "keystore_secrets.initialized")
    private val pendingAliasMarker = File(directory, "keystore_pending_alias.txt")
    private val random = SecureRandom()
    private var values: Map<String, String> = linkedMapOf()
    private var currentVersion = 1
    private val magic = byteArrayOf(0x53, 0x54, 0x4d, 0x53)

    private class TransactionMarker : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TransactionMarker>
    }

    override suspend fun <T> inSecretTransaction(block: suspend () -> T): T = withContext(ioDispatcher) {
        if (coroutineContext[TransactionMarker] != null) block()
        else secretTransactionMutex.withLock { withContext(TransactionMarker()) { block() } }
    }

    private suspend fun <T> ioLocked(block: suspend () -> T): T = withContext(ioDispatcher) {
        if (coroutineContext[TransactionMarker] != null) block()
        else secretTransactionMutex.withLock { block() }
    }

    /**
     * A missing file is a valid first-install state only when there is no
     * persisted AI state and no previous initialization marker.
     */
    suspend fun initialize(hasPersistedData: Boolean? = null) = ioLocked {
        val persisted = hasPersistedData ?: initializedMarker.exists()
        directory.mkdirs()
        if (!file.exists()) {
            if (persisted || initializedMarker.exists()) fail("secret_store_missing")
            cipher.createKey(currentVersion)
            values = linkedMapOf()
            persist(values, currentVersion)
            initializedMarker.createNewFile()
        } else {
            val decoded = decode(file.readBytes())
            currentVersion = decoded.first
            values = decoded.second
            if (!initializedMarker.exists()) initializedMarker.createNewFile()
        }
    }

    override suspend fun get(ref: String): SecretMaterial? = ioLocked {
        validateRef(ref)
        values[ref]?.let(SecretMaterial::of)
    }

    override suspend fun has(ref: String): Boolean = ioLocked {
        validateRef(ref)
        values.containsKey(ref)
    }

    override suspend fun put(ref: String, secret: SecretMaterial) = ioLocked {
        validateRef(ref)
        val raw = secret.unsafeReveal()
        require(raw.toByteArray().size <= 8192)
        val next = values.toMutableMap()
        next[ref] = raw
        require(next.size <= 256)
        persist(next, currentVersion)
        values = next
    }

    override suspend fun delete(ref: String) = ioLocked {
        validateRef(ref)
        val next = values.toMutableMap()
        next.remove(ref)
        persist(next, currentVersion)
        values = next
    }

    suspend fun rotateKey() = ioLocked {
        if (listBackupIdsUnlocked().isNotEmpty()) check(false) { "Pending secret transaction backups" }
        val old = currentVersion
        val next = old + 1
        atomic(pendingAliasMarker, next.toString().toByteArray())
        val temp = File(directory, ".tmp.${UUID.randomUUID()}")
        var createdNextAlias = false
        var renamed = false
        try {
            cipher.createKey(next)
            createdNextAlias = true
            writeSynced(temp, envelope(next, encodePayload(values)))
            val parsed = decodeBytes(temp.readBytes())
            check(parsed.second == values) { "Secret rotation verification failed" }
            moveRotationFile(temp.toPath(), file.toPath())
            renamed = true
            currentVersion = next
            Files.deleteIfExists(pendingAliasMarker.toPath())
            if (listBackupIdsUnlocked().none { backupUsesVersion(it, old) }) {
                try {
                    cipher.deleteKey(old)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Alias cleanup is retried by cleanupOldAliases on a later startup.
                }
            }
        } catch (failure: Throwable) {
            if (!renamed && createdNextAlias) {
                try {
                    cipher.deleteKey(next)
                    Files.deleteIfExists(pendingAliasMarker.toPath())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (_: Exception) {
                    // Keep the marker so startup cleanup can retry this alias.
                }
            }
            throw failure
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    override suspend fun writeEncryptedBackup(txId: String, refsToBackup: Set<String>) = ioLocked {
        val backup = backupFile(txId)
        val snapshot = refsToBackup.associateWith { values[it] }
        val bytes = snapshot.entries.joinToString("\n") { (ref, secret) ->
            "${enc(ref)}\t${secret?.let(::enc) ?: "-"}"
        }.toByteArray()
        atomic(backup, envelope(currentVersion, bytes))
    }

    override suspend fun restoreEncryptedBackup(txId: String): Map<String, SecretMaterial?> = ioLocked {
        val (_, bytes) = decodePayload(backupFile(txId).readBytes())
        String(bytes).lineSequence().filter { it.isNotEmpty() }.associate { line ->
            val parts = line.split('\t')
            if (parts.size != 2) fail("secret_backup_corrupted")
            dec(parts[0]) to if (parts[1] == "-") null else SecretMaterial.of(dec(parts[1]))
        }
    }

    override suspend fun deleteEncryptedBackup(txId: String) = ioLocked {
        Files.deleteIfExists(backupFile(txId).toPath())
        Unit
    }

    private fun backupFile(txId: String): File {
        if (!isValidBackupTxId(txId)) throw SecurityException("Invalid backup transaction ID")
        val canonicalDirectory = directory.canonicalFile
        val candidate = File(directory, "tx_backup_$txId.enc").canonicalFile
        if (candidate.parentFile != canonicalDirectory) throw SecurityException("Backup path escapes its directory")
        return candidate
    }

    override suspend fun listBackupIds(prefix: String?): Set<String> = ioLocked { listBackupIdsUnlocked().filter { prefix == null || it.startsWith(prefix) }.toSet() }

    suspend fun cleanupOldAliases() = ioLocked {
        val referenced = listBackupIdsUnlocked().map { id ->
            decode(File(directory, "tx_backup_$id.enc").readBytes()).first
        }.toSet() + currentVersion
        (1 until currentVersion).filterNot { it in referenced }.forEach { version ->
            try {
                cipher.deleteKey(version)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Cleanup is idempotent and retried on the next startup.
            }
        }
        val pending = pendingAliasMarker.takeIf { it.exists() }?.readText()?.toIntOrNull()
            ?: return@ioLocked
        if (pending > currentVersion && pending !in referenced) {
            try {
                cipher.deleteKey(pending)
                Files.deleteIfExists(pendingAliasMarker.toPath())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep the marker so cleanup can retry on the next startup.
            }
        } else if (pending <= currentVersion) {
            Files.deleteIfExists(pendingAliasMarker.toPath())
        }
    }

    private fun backupUsesVersion(id: String, version: Int): Boolean = try {
        decode(File(directory, "tx_backup_$id.enc").readBytes()).first == version
    } catch (e: SecretStoreIntegrityException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        fail("secret_backup_corrupted")
    }

    private fun validateRef(ref: String) {
        require(ref.isNotBlank() && ref.length <= 128)
    }

    private fun encodePayload(map: Map<String, String>) = map.entries.joinToString("\n") {
        "${enc(it.key)}\t${enc(it.value)}"
    }.toByteArray()

    private fun decode(fileBytes: ByteArray) = decodeBytes(fileBytes)

    private fun decodeBytes(bytes: ByteArray): Pair<Int, Map<String, String>> = try {
        if (bytes.size > MAX_BYTES || bytes.size < 21) fail("secret_store_corrupted")
        val buffer = ByteBuffer.wrap(bytes)
        val gotMagic = ByteArray(4).also(buffer::get)
        val schema = buffer.short.toInt()
        val version = buffer.short.toInt()
        val ivLength = buffer.get().toInt()
        if (!gotMagic.contentEquals(magic) || schema != 1 || version <= 0 || ivLength != 12) fail("secret_store_corrupted")
        val iv = ByteArray(ivLength).also(buffer::get)
        val encrypted = ByteArray(buffer.remaining()).also(buffer::get)
        val plaintext = cipher.decrypt(version, iv, aad(version), encrypted)
        version to String(plaintext).lineSequence().filter { it.isNotEmpty() }.associate { row ->
            val parts = row.split('\t')
            if (parts.size != 2) fail("secret_store_corrupted")
            val ref = dec(parts[0])
            validateRef(ref)
            ref to dec(parts[1])
        }.also { values ->
            if (values.size > 256 || values.values.any { it.toByteArray().size > 8192 }) fail("secret_store_corrupted")
        }
    } catch (e: SecretStoreIntegrityException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        fail("secret_store_corrupted")
    }

    private fun decodePayload(bytes: ByteArray): Pair<Int, ByteArray> = try {
        if (bytes.size > MAX_BYTES || bytes.size < 21) fail("secret_store_corrupted")
        val buffer = ByteBuffer.wrap(bytes)
        val gotMagic = ByteArray(4).also(buffer::get)
        val schema = buffer.short.toInt()
        val version = buffer.short.toInt()
        val ivLength = buffer.get().toInt()
        if (!gotMagic.contentEquals(magic) || schema != 1 || version <= 0 || ivLength != 12) fail("secret_store_corrupted")
        val iv = ByteArray(ivLength).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
        version to cipher.decrypt(version, iv, aad(version), ciphertext)
    } catch (e: SecretStoreIntegrityException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        fail("secret_store_corrupted")
    }

    private fun envelope(version: Int, plaintext: ByteArray): ByteArray {
        val iv = ByteArray(12).also(random::nextBytes)
        val ciphertext = cipher.encrypt(version, iv, aad(version), plaintext)
        val result = ByteBuffer.allocate(9 + iv.size + ciphertext.size)
            .put(magic).putShort(1).putShort(version.toShort()).put(iv.size.toByte()).put(iv).put(ciphertext).array()
        require(result.size <= MAX_BYTES)
        return result
    }

    private fun aad(version: Int) = ByteBuffer.allocate(8).put(magic).putShort(1).putShort(version.toShort()).array()
    private fun persist(next: Map<String, String>, version: Int) = atomic(file, envelope(version, encodePayload(next)))

    private fun atomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".tmp.${UUID.randomUUID()}")
        try {
            writeSynced(temp, bytes)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun writeSynced(target: File, bytes: ByteArray) {
        FileChannel.open(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    private fun listBackupIdsUnlocked() = directory.listFiles()
        ?.mapNotNull { Regex("^tx_backup_(.+)\\.enc$").matchEntire(it.name)?.groupValues?.get(1) }
        ?.toSet() ?: emptySet()

    private fun enc(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray())
    private fun dec(value: String) = String(java.util.Base64.getDecoder().decode(value))
    private fun fail(code: String): Nothing = throw SecretStoreIntegrityException(
        DomainError.IntegrityFailed(code, "Encrypted secret data failed integrity validation"),
    )

    companion object {
        const val MAX_BYTES = 1024 * 1024
    }
}
