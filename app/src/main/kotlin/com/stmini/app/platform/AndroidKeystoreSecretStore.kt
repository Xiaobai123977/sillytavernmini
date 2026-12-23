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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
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
            init(KeyGenParameterSpec.Builder(alias(aliasVersion), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(false).build())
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
    override fun deleteKey(aliasVersion: Int) { store.deleteEntry(alias(aliasVersion)) }
}

interface TransactionalSecretBackupStore {
    suspend fun <T> inSecretTransaction(block: suspend () -> T): T
    suspend fun writeEncryptedBackup(txId: String, refsToBackup: Set<String>)
    suspend fun restoreEncryptedBackup(txId: String): Map<String, SecretMaterial?>
    suspend fun deleteEncryptedBackup(txId: String)
    suspend fun listBackupIds(): Set<String>
}

class SecretStoreIntegrityException(val domainError: DomainError.IntegrityFailed) : Exception(domainError.code)

class AndroidKeystoreSecretStore(
    private val directory: File,
    private val cipher: SecretCipher = AndroidKeystoreCipher(),
    val secretTransactionMutex: Mutex = Mutex(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SecretStore, TransactionalSecretBackupStore {
    private val file = File(directory, "keystore_secrets.enc")
    private val random = SecureRandom()
    private var values: Map<String, String> = linkedMapOf()
    private var currentVersion = 1
    private val magic = byteArrayOf(0x53, 0x54, 0x4d, 0x53)
    private class TransactionMarker : AbstractCoroutineContextElement(Key) { companion object Key : CoroutineContext.Key<TransactionMarker> }

    override suspend fun <T> inSecretTransaction(block: suspend () -> T): T = withContext(ioDispatcher) {
        if (coroutineContext[TransactionMarker] != null) block()
        else secretTransactionMutex.withLock { withContext(TransactionMarker()) { block() } }
    }
    private suspend fun <T> ioLocked(block: suspend () -> T): T = withContext(ioDispatcher) {
        if (coroutineContext[TransactionMarker] != null) block() else secretTransactionMutex.withLock { block() }
    }

    suspend fun initialize() = ioLocked {
        directory.mkdirs()
        if (!file.exists()) {
            cipher.createKey(currentVersion)
            values = linkedMapOf()
            persist(values, currentVersion)
        } else {
            val decoded = decode(file.readBytes())
            currentVersion = decoded.first
            values = decoded.second
        }
    }

    override suspend fun get(ref: String): SecretMaterial? = ioLocked { validateRef(ref); values[ref]?.let(SecretMaterial::of) }
    override suspend fun has(ref: String): Boolean = ioLocked { validateRef(ref); values.containsKey(ref) }
    override suspend fun put(ref: String, secret: SecretMaterial) = ioLocked {
        validateRef(ref); val raw = secret.unsafeReveal(); require(raw.toByteArray().size <= 8192)
        val next = values.toMutableMap(); next[ref] = raw
        require(next.size <= 256); persist(next, currentVersion); values = next
    }
    override suspend fun delete(ref: String) = ioLocked {
        validateRef(ref); val next = values.toMutableMap(); next.remove(ref); persist(next, currentVersion); values = next
    }

    suspend fun rotateKey(): Unit = ioLocked {
        check(listBackupIdsUnlocked().isEmpty()) { "Pending secret transaction backups" }
        val old = currentVersion
        val next = old + 1
        cipher.createKey(next)
        val plaintext = encodePayload(values)
        val envelope = envelope(next, plaintext)
        val temp = File(directory, ".tmp.${java.util.UUID.randomUUID()}")
        try {
            writeSynced(temp, envelope)
            val parsed = decodeBytes(temp.readBytes())
            check(parsed.second == values)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            currentVersion = next
            if (listBackupIdsUnlocked().none { runCatching { decode(File(directory,"tx_backup_$it.enc").readBytes()).first == old }.getOrDefault(true) }) runCatching { cipher.deleteKey(old) }
        } finally { Files.deleteIfExists(temp.toPath()) }
    }

    override suspend fun writeEncryptedBackup(txId: String, refsToBackup: Set<String>) = ioLocked {
        require(txId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val snapshot = refsToBackup.associateWith { values[it] }
        val json = snapshot.entries.joinToString("\n") { (ref, secret) -> "${enc(ref)}\t${secret?.let { enc(it) } ?: "-"}" }.toByteArray()
        atomic(File(directory, "tx_backup_$txId.enc"), envelope(currentVersion, json))
    }
    override suspend fun restoreEncryptedBackup(txId: String): Map<String, SecretMaterial?> = ioLocked {
        val (_, bytes) = decodePayload(File(directory, "tx_backup_$txId.enc").readBytes())
        String(bytes).lineSequence().filter { it.isNotEmpty() }.associate { line ->
            val parts = line.split('\t'); dec(parts[0]) to if (parts[1] == "-") null else SecretMaterial.of(dec(parts[1]))
        }
    }
    override suspend fun deleteEncryptedBackup(txId: String) = ioLocked { Files.deleteIfExists(File(directory, "tx_backup_$txId.enc").toPath()); Unit }
    override suspend fun listBackupIds(): Set<String> = ioLocked { listBackupIdsUnlocked() }
    suspend fun cleanupOldAliases() = ioLocked {
        val referenced = (listBackupIdsUnlocked().mapNotNull { id -> runCatching { decode(File(directory,"tx_backup_$id.enc").readBytes()).first }.getOrNull() } + currentVersion).toSet()
        (1..currentVersion).filterNot { it in referenced }.forEach { runCatching { cipher.deleteKey(it) } }
    }

    private fun validateRef(ref: String) { require(ref.isNotBlank() && ref.length <= 128) }
    private fun encodePayload(map: Map<String,String>) = map.entries.joinToString("\n") { "${enc(it.key)}\t${enc(it.value)}" }.toByteArray()
    private fun decode(fileBytes: ByteArray) = decodeBytes(fileBytes)
    private fun decodeBytes(bytes: ByteArray): Pair<Int, Map<String,String>> = try {
        if (bytes.size > MAX_BYTES || bytes.size < 21) fail()
        val buffer = ByteBuffer.wrap(bytes)
        val gotMagic = ByteArray(4).also(buffer::get)
        val schema = buffer.short.toInt(); val version = buffer.short.toInt(); val ivLength = buffer.get().toInt()
        if (!gotMagic.contentEquals(magic) || schema != 1 || version <= 0 || ivLength != 12) fail()
        val iv = ByteArray(ivLength).also(buffer::get); val encrypted = ByteArray(buffer.remaining()).also(buffer::get)
        val plaintext = cipher.decrypt(version, iv, aad(version), encrypted)
        version to String(plaintext).lineSequence().filter { it.isNotEmpty() }.associate { row -> val p=row.split('\t'); val ref=dec(p[0]); validateRef(ref); ref to dec(p[1]) }.also { if (it.size > 256 || it.values.any { s -> s.toByteArray().size > 8192 }) fail() }
    } catch (e: SecretStoreIntegrityException) { throw e } catch (_: Throwable) { fail() }
    private fun decodePayload(bytes: ByteArray): Pair<Int, ByteArray> {
        if (bytes.size > MAX_BYTES || bytes.size < 21) fail()
        return try { val b=ByteBuffer.wrap(bytes); val m=ByteArray(4).also(b::get); val s=b.short.toInt(); val v=b.short.toInt(); val n=b.get().toInt(); if(!m.contentEquals(magic)||s!=1||n!=12) fail(); val iv=ByteArray(n).also(b::get); val ct=ByteArray(b.remaining()).also(b::get); v to cipher.decrypt(v,iv,aad(v),ct) } catch (_: Throwable) { fail() }
    }
    private fun envelope(version: Int, plaintext: ByteArray): ByteArray { val iv=ByteArray(12).also(random::nextBytes); val ct=cipher.encrypt(version,iv,aad(version),plaintext); val result=ByteBuffer.allocate(9+iv.size+ct.size).put(magic).putShort(1).putShort(version.toShort()).put(iv.size.toByte()).put(iv).put(ct).array(); require(result.size<=MAX_BYTES); return result }
    private fun aad(version: Int)=ByteBuffer.allocate(8).put(magic).putShort(1).putShort(version.toShort()).array()
    private fun persist(next: Map<String,String>, version: Int) = atomic(file,envelope(version,encodePayload(next)))
    private fun atomic(target: File, bytes: ByteArray) { target.parentFile?.mkdirs(); val temp=File(target.parentFile,".tmp.${java.util.UUID.randomUUID()}"); try { writeSynced(temp,bytes); Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING) } finally { Files.deleteIfExists(temp.toPath()) } }
    private fun writeSynced(target: File, bytes: ByteArray) { FileChannel.open(target.toPath(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE).use { ch -> val b=ByteBuffer.wrap(bytes); while(b.hasRemaining()) ch.write(b); ch.force(true) } }
    private fun listBackupIdsUnlocked() = directory.listFiles()?.mapNotNull { Regex("^tx_backup_(.+)\\.enc$").matchEntire(it.name)?.groupValues?.get(1) }?.toSet() ?: emptySet()
    private fun enc(s: String)=java.util.Base64.getEncoder().encodeToString(s.toByteArray())
    private fun dec(s: String)=String(java.util.Base64.getDecoder().decode(s))
    private fun fail(): Nothing = throw SecretStoreIntegrityException(DomainError.IntegrityFailed("secret_store_corrupted", "Encrypted secret data failed integrity validation"))
    companion object { const val MAX_BYTES=1024*1024 }
}
