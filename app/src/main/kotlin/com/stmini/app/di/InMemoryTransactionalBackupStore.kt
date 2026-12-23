package com.stmini.app.di

import com.stmini.app.platform.TransactionalSecretBackupStore
import com.stmini.core.model.SecretMaterial
import com.stmini.core.model.SecretStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class InMemoryTransactionalBackupStore(private val secrets: SecretStore) : TransactionalSecretBackupStore {
    private val mutex = Mutex()
    private val backups = ConcurrentHashMap<String, Map<String, SecretMaterial?>>()
    override suspend fun <T> inSecretTransaction(block: suspend () -> T): T = mutex.withLock { block() }
    override suspend fun writeEncryptedBackup(txId: String, refsToBackup: Set<String>) { backups[txId] = refsToBackup.associateWith { secrets.get(it) } }
    override suspend fun restoreEncryptedBackup(txId: String): Map<String, SecretMaterial?> = backups[txId] ?: error("backup missing")
    override suspend fun deleteEncryptedBackup(txId: String) { backups.remove(txId) }
    override suspend fun listBackupIds(prefix: String?): Set<String> = backups.keys.filter { prefix == null || it.startsWith(prefix) }.toSet()
}
