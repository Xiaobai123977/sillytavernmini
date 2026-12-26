package com.stmini.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/** 资料库作用域：全局文档所有聊天可见，角色/单聊文档严格按 scopeId 隔离。 */
enum class DataBankScope(val labelZh: String) {
    GLOBAL("全局"),
    CHARACTER("角色"),
    CHAT("单聊"),
}

/** 资料库文档元数据（原文按块拆分后不入库重存整段）。 */
@Serializable
data class DataBankDocument(
    val id: String,
    val title: String,
    val fileName: String,
    val mimeType: String,
    val scope: DataBankScope,
    val scopeId: String? = null,
    val enabled: Boolean = true,
    val charCount: Int,
    val chunkCount: Int,
    val addedAtEpochMs: Long,
    val updatedAtEpochMs: Long,
)

/** 文档切分后的一个文本块。 */
@Serializable
data class DataBankChunk(
    val id: String,
    val documentId: String,
    val chunkIndex: Int,
    val text: String,
    val charCount: Int,
)

/** 资料库召回配置（纯 JVM 模型，全部带安全默认值）。 */
@Serializable
data class DataBankRecallConfig(
    val enabled: Boolean = true,
    val topK: Int = 4,
    val minScore: Double = 0.15,
    val chunkSizeChars: Int = 600,
    val chunkOverlapChars: Int = 100,
    val maxInjectChars: Int = 2400,
    val injectTemplate: String = "[资料库参考 · {{title}}]\n{{text}}",
)

/** 一次混合检索命中：score ∈ [0,1]，usedVector 表示本次评分融合了向量余弦相似度。 */
data class DataBankHit(
    val documentId: String,
    val documentTitle: String,
    val chunkIndex: Int,
    val text: String,
    val score: Double,
    val usedVector: Boolean,
)

/** 资料库完整状态快照：配置 + 文档列表 + 按文档分组的文本块。 */
@Serializable
data class DataBankSnapshot(
    val config: DataBankRecallConfig = DataBankRecallConfig(),
    val documents: List<DataBankDocument> = emptyList(),
    val chunksByDocId: Map<String, List<DataBankChunk>> = emptyMap(),
)

/** 资料库持久化端口：快照与派生向量分键原子提交。 */
interface DataBankStorePort {
    suspend fun loadSnapshot(): DataBankSnapshot
    suspend fun saveSnapshot(snapshot: DataBankSnapshot)
    suspend fun loadVectors(): Map<String, FloatArray>
    suspend fun saveVectors(vectors: Map<String, FloatArray>)
}

/** 进程内资料库存储（测试与无持久化场景使用）。 */
class InMemoryDataBankStore : DataBankStorePort {
    private val lock = Any()
    private var snapshot: DataBankSnapshot = DataBankSnapshot()
    private var vectors: Map<String, FloatArray> = emptyMap()

    override suspend fun loadSnapshot(): DataBankSnapshot = synchronized(lock) { snapshot }

    override suspend fun saveSnapshot(snapshot: DataBankSnapshot) {
        synchronized(lock) { this.snapshot = snapshot }
    }

    override suspend fun loadVectors(): Map<String, FloatArray> = synchronized(lock) { vectors }

    override suspend fun saveVectors(vectors: Map<String, FloatArray>) {
        synchronized(lock) { this.vectors = HashMap(vectors) }
    }
}

/** 资料库 JSON 编解码：宽容解码、未知字段忽略、越界数据按上限截断、损坏数据回落默认值。 */
object DataBankCodec {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    private const val MAX_DOCUMENTS = 200
    private const val MAX_CHUNKS_PER_DOC = 200
    private const val MAX_TEXT_CHARS = 512 * 1024

    fun encodeSnapshot(snapshot: DataBankSnapshot): String =
        json.encodeToString(DataBankSnapshot.serializer(), snapshot)

    fun decodeSnapshot(raw: String?): DataBankSnapshot = runCatching {
        val text = raw?.takeIf { it.isNotBlank() } ?: return DataBankSnapshot()
        val decoded = json.decodeFromString(DataBankSnapshot.serializer(), text)
        decoded.copy(
            documents = decoded.documents.take(MAX_DOCUMENTS),
            chunksByDocId = decoded.chunksByDocId.mapValues { (_, chunks) ->
                chunks.take(MAX_CHUNKS_PER_DOC).map { c -> if (c.text.length > MAX_TEXT_CHARS) c.copy(text = c.text.take(MAX_TEXT_CHARS), charCount = MAX_TEXT_CHARS) else c }
            },
        )
    }.getOrDefault(DataBankSnapshot())

    fun encodeVectors(vectors: Map<String, FloatArray>): String {
        val obj: JsonObject = buildJsonObject {
            vectors.forEach { (id, values) -> put(id, JsonArray(values.map { JsonPrimitive(it.toDouble()) })) }
        }
        return obj.toString()
    }

    fun decodeVectors(raw: String?): Map<String, FloatArray> = runCatching {
        val text = raw?.takeIf { it.isNotBlank() } ?: return emptyMap()
        val obj = json.parseToJsonElement(text).jsonObject
        val out = LinkedHashMap<String, FloatArray>()
        for ((id, element) in obj) {
            val arr = element as? JsonArray ?: continue
            val values = FloatArray(arr.size) { i -> ((arr[i] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } ?: 0.0).toFloat() }
            if (values.isNotEmpty()) out[id] = values
        }
        out
    }.getOrDefault(emptyMap())
}
