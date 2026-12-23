package com.stmini.core.llm

import com.stmini.core.model.ModelCatalogCacheStore
import com.stmini.core.model.ModelCatalogStatus
import com.stmini.core.model.RemoteModelInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

class ModelCatalogRegistry(
    private val cacheStore: ModelCatalogCacheStore? = null,
    okHttpClient: OkHttpClient = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build(),
    private val privateRequestFilter: PrivateRequestFilter = PrivateRequestFilter(),
    private val catalogUrl: String = DEFAULT_CATALOG_URL,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class CatalogModel(val name: String, val context: Int, val output: Int, val vision: Boolean, val pdf: Boolean, val reasoning: Boolean, val video: Boolean)
    private data class CatalogProvider(val name: String, val api: String?, val models: Map<String, CatalogModel>)
    private data class Cached(val at: Long, val data: Map<String, CatalogProvider>)
    private val mutex = Mutex()
    private val client = privateRequestFilter.clientBuilder(okHttpClient).callTimeout(30, TimeUnit.SECONDS).build()
    private val json = Json { ignoreUnknownKeys = true }
    private var remote: Map<String, CatalogProvider> = emptyMap()
    private var updatedAt: Long? = null
    private var lastError: String? = null
    private var lastRefreshAttempt = 0L
    private val state = MutableStateFlow(statusOf("bundled"))
    val status: StateFlow<ModelCatalogStatus> = state.asStateFlow()

    suspend fun restoreFromCache() {
        val store = cacheStore ?: return
        try {
            mutex.withLock {
                val raw = store.read() ?: return@withLock
                val cached = decodeCache(raw)
                if (cached == null) {
                    store.delete()
                } else {
                    remote = cached.data
                    updatedAt = cached.at
                    lastError = null
                    publish(if (clock() - cached.at < TTL_MS) "cache" else "stale-cache")
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: Error) { throw error
        } catch (error: Exception) { lastError = safeError(error); publish(if (remote.isEmpty()) "bundled" else "cache", lastError) }
    }

    suspend fun refresh(force: Boolean = false): ModelCatalogStatus {
        val observedAttempt = lastRefreshAttempt
        return try {
            mutex.withLock {
                if (observedAttempt != lastRefreshAttempt) return@withLock status.value
                if (!force && remote.isNotEmpty() && updatedAt?.let { clock() - it < TTL_MS } == true) return@withLock status.value
                try {
                    val request = Request.Builder().url(catalogUrl).get().build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("catalog HTTP ${response.code}")
                        val bytes = readLimited(response.body?.byteStream() ?: throw IOException("empty catalog response"), MAX_BYTES)
                        val parsed = parseRemote(json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject)
                        if (parsed.isEmpty()) throw IOException("empty catalog")
                        remote = parsed
                        updatedAt = clock()
                        lastError = null
                        cacheStore?.write(encodeCache(Cached(updatedAt!!, parsed)))
                        publish("remote")
                    }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (error: Error) { throw error
                } catch (error: Exception) {
                    lastError = safeError(error)
                    publish(if (remote.isNotEmpty()) "stale-cache" else "bundled", lastError)
                }
                lastRefreshAttempt++
                state.value
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (error: Error) { throw error }
    }

    fun lookup(providerHint: String, modelId: String, modelName: String? = null): RemoteModelInfo? {
        val first = lookupIn(remote, providerHint, modelId, modelName) ?: lookupIn(bundled(), providerHint, modelId, modelName)
        val hit = first ?: matchAnywhere(remote, modelId) ?: matchAnywhere(bundled(), modelId) ?: return null
        return hit.toRemote(modelId, modelName)
    }

    fun enrich(model: RemoteModelInfo, providerHint: String): RemoteModelInfo {
        val hit = lookup(providerHint, model.id, model.displayName) ?: return model
        return model.copy(
            displayName = model.displayName.ifBlank { hit.displayName }, contextWindow = model.contextWindow?.takeIf { it > 0 } ?: hit.contextWindow,
            maxOutputTokens = model.maxOutputTokens?.takeIf { it > 0 } ?: hit.maxOutputTokens,
            vision = model.vision || hit.vision, pdf = hit.pdf, reasoning = model.reasoning || hit.reasoning, video = model.video || hit.video,
        )
    }

    private fun publish(source: String, error: String? = lastError) { state.value = statusOf(source, error) }
    private fun statusOf(source: String, error: String? = lastError): ModelCatalogStatus {
        val providers = if (remote.isEmpty()) bundled() else remote
        return ModelCatalogStatus(source, providers.size, providers.values.sumOf { it.models.size }, updatedAt, error)
    }
    private fun bundled() = BundledModelCatalog.providers.mapValues { (_, provider) -> CatalogProvider(provider.name, provider.api, provider.models.mapValues { (_, m) -> CatalogModel(m.name, m.context, m.output, m.vision, m.pdf, m.reasoning, m.video) }) }

    private fun parseRemote(root: JsonObject): Map<String, CatalogProvider> = buildMap {
        root.forEach { (key, value) ->
            val provider = value as? JsonObject ?: return@forEach
            val models = buildMap<String, CatalogModel> {
                val rawModels = provider["models"] as? JsonObject ?: return@buildMap
                rawModels.forEach modelLoop@{ (id, raw) ->
                    val m = raw as? JsonObject ?: return@modelLoop
                    val modalities = m["modalities"] as? JsonObject
                    val input = modalities?.get("input") as? JsonArray
                    val inputs = input?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
                    val limit = m["limit"] as? JsonObject
                    put(id, CatalogModel(m.string("name") ?: id, limit?.int("context") ?: 0, limit?.int("output") ?: 0,
                        if (modalities == null) m.bool("attachment") ?: false else "image" in inputs,
                        "pdf" in inputs, m.bool("reasoning") ?: false, "video" in inputs))
                }
            }
            put(key, CatalogProvider(provider.string("name") ?: key, provider.string("api"), models))
        }
    }

    private fun decodeCache(raw: String): Cached? = try {
        val root = json.parseToJsonElement(raw).jsonObject
        val version = root.int("v") ?: return null
        val at = root.long("at") ?: return null
        val data = root["data"] as? JsonObject ?: return null
        when (version) {
            4 -> Cached(at, decodeV4(data))
            3 -> Cached(at, parseRemote(data))
            else -> null
        }
    } catch (_: Exception) { null }

    private fun decodeV4(data: JsonObject): Map<String, CatalogProvider> = buildMap {
        data.forEach { (id, value) ->
            val fields = value.jsonArray
            val models = buildMap {
                fields[2].jsonObject.forEach { (modelId, raw) ->
                    val m = raw.jsonArray
                    put(modelId, CatalogModel(m[0].jsonPrimitive.content, m[1].jsonPrimitive.int, m[2].jsonPrimitive.int, m[3].jsonPrimitive.boolean, m[6].jsonPrimitive.boolean, m[4].jsonPrimitive.boolean, m[5].jsonPrimitive.boolean))
                }
            }
            put(id, CatalogProvider(fields[0].jsonPrimitive.content, fields.getOrNull(1)?.jsonPrimitive?.contentOrNull, models))
        }
    }

    private fun encodeCache(cached: Cached): String = buildJsonObject {
        put("v", 4); put("at", cached.at)
        put("data", buildJsonObject {
            cached.data.forEach { (id, provider) -> put(id, buildJsonArray {
                add(provider.name); add(provider.api?.let(::JsonPrimitive) ?: JsonNull)
                add(buildJsonObject { provider.models.forEach { (modelId, m) -> put(modelId, buildJsonArray { add(m.name); add(m.context); add(m.output); add(m.vision); add(m.reasoning); add(m.video); add(m.pdf) }) } })
            }) }
        })
    }.toString()

    private fun lookupIn(source: Map<String, CatalogProvider>, providerHint: String, modelId: String, modelName: String?): CatalogModel? {
        val aliases = aliases(providerHint)
        val wanted = normalize(modelId)
        val wantedName = modelName?.let(::normalize)
        for (key in aliases) {
            source[key]?.models?.let { models ->
                models[modelId]?.let { return it }
                models.entries.firstOrNull { normalize(it.key) == wanted || (wantedName != null && normalize(it.value.name) == wantedName) }?.let { return it.value }
            }
        }
        return null
    }
    private fun matchAnywhere(source: Map<String, CatalogProvider>, modelId: String): CatalogModel? {
        val wanted = tokens(modelId)
        if (wanted.isEmpty()) return null
        var any: CatalogModel? = null
        var official: CatalogModel? = null
        source.forEach { (providerKey, provider) -> provider.models.forEach { (id, model) ->
            if (tokens(id) == wanted) {
                any = any ?: model
                if (normalize(providerKey) == wanted.first() || provider.api?.contains(".${wanted.first()}.") == true || provider.api == "https://api.${wanted.first()}.com") official = official ?: model
            }
        } }
        return official ?: any
    }
    private fun aliases(provider: String): List<String> {
        val id = normalize(provider)
        val alias = when (id) { "gemini", "googledeepmind" -> "google"; "qwen", "dashscope", "tongyi" -> "alibaba"; "glm", "zhipu" -> "zhipuai"; "moonshot", "kimi" -> "moonshotai"; "grok", "xai" -> "xai"; else -> id }
        return listOf(id, alias, id.removePrefix("ai-")).distinct()
    }
    private fun normalize(value: String) = value.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    private fun tokens(value: String): List<String> = normalize(value.substringAfterLast('/')).split('-').filter { it.isNotEmpty() }.let { if (it.size > 1 && it.last() in setOf("latest", "preview")) it.dropLast(1) else it }
    private fun CatalogModel.toRemote(id: String, requestedName: String?) = RemoteModelInfo(id, requestedName?.takeIf { it.isNotBlank() } ?: name, context, output, vision, pdf, reasoning, video)
    private fun safeError(error: Exception) = when (error) { is IOException -> "Catalog network or I/O failure"; else -> "Catalog response could not be parsed" }
    private fun readLimited(input: java.io.InputStream, limit: Int): ByteArray {
        input.use { stream -> val out = ByteArrayOutputStream(); val buffer = ByteArray(8192); while (true) { val count = stream.read(buffer); if (count < 0) break; if (out.size() + count > limit) throw IOException("catalog response exceeds limit"); out.write(buffer, 0, count) }; return out.toByteArray() }
    }
    private fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.long(key: String) = this[key]?.jsonPrimitive?.longOrNull
    private fun JsonObject.bool(key: String) = this[key]?.jsonPrimitive?.booleanOrNull

    companion object {
        const val DEFAULT_CATALOG_URL = "https://models.dev/api.json"
        const val MAX_BYTES = 16 * 1024 * 1024
        const val TTL_MS = 14L * 24 * 60 * 60 * 1000
        fun defaultOffline() = ModelCatalogRegistry()
    }
}
