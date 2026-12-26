package com.stmini.core.storage.databank

import com.stmini.core.model.Clock
import com.stmini.core.model.DataBankCodec
import com.stmini.core.model.DataBankSnapshot
import com.stmini.core.model.DataBankStorePort
import com.stmini.core.storage.store.RecoverableBlobStore
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 资料库持久化实现：快照与派生向量分别以 "databank_state" / "databank_vectors"
 * 两个键原子提交到 RecoverableBlobStore，备份恢复后可完整重载。
 */
class JvmDataBankStore(
    private val blobs: RecoverableBlobStore,
    @Suppress("unused") private val clock: Clock,
) : DataBankStorePort {
    companion object {
        const val KEY_STATE = "databank_state"
        const val KEY_VECTORS = "databank_vectors"
    }

    private val lock = ReentrantLock()

    override suspend fun loadSnapshot(): DataBankSnapshot = lock.withLock {
        runCatching { blobs.read(KEY_STATE) }
            .getOrNull()
            ?.let { bytes -> runCatching { DataBankCodec.decodeSnapshot(String(bytes, Charsets.UTF_8)) }.getOrNull() }
            ?: DataBankSnapshot()
    }

    override suspend fun saveSnapshot(snapshot: DataBankSnapshot) = lock.withLock {
        val bytes = DataBankCodec.encodeSnapshot(snapshot).toByteArray(Charsets.UTF_8)
        blobs.put(KEY_STATE, bytes)
        Unit
    }

    override suspend fun loadVectors(): Map<String, FloatArray> = lock.withLock {
        runCatching { blobs.read(KEY_VECTORS) }
            .getOrNull()
            ?.let { bytes -> runCatching { DataBankCodec.decodeVectors(String(bytes, Charsets.UTF_8)) }.getOrNull() }
            ?: emptyMap()
    }

    override suspend fun saveVectors(vectors: Map<String, FloatArray>) = lock.withLock {
        val bytes = DataBankCodec.encodeVectors(vectors).toByteArray(Charsets.UTF_8)
        blobs.put(KEY_VECTORS, bytes)
        Unit
    }

    /** 从底层存储重新加载（备份恢复后调用）。JVM 实现每次读取即最新状态，保留以满足端口语义。 */
    fun reloadFromStore() {
        lock.withLock { runCatching { blobs.read(KEY_STATE) } }
    }
}
