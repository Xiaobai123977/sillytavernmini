package com.stmini.core.storage.store

import com.stmini.core.model.RuntimeStatePersistencePort

/** Runtime state adapter over the storage module's recoverable atomic blob store. */
class RecoverableRuntimeStatePersistence(private val store: RecoverableBlobStore) : RuntimeStatePersistencePort {
    override suspend fun load(key: String): ByteArray? = store.read(storageKey(key))
    override suspend fun save(key: String, bytes: ByteArray) { store.put(storageKey(key), bytes) }
    override suspend fun delete(key: String) { store.remove(storageKey(key)) }

    private fun storageKey(key: String): String {
        require(key.isNotBlank() && key.length <= 240 && key.none { it == '/' || it == '\\' })
        return "runtime.state.$key"
    }
}
