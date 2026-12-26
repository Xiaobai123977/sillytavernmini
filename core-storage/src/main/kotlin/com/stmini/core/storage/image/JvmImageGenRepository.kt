package com.stmini.core.storage.image

import com.stmini.core.model.*
import com.stmini.core.storage.store.BlobBatchOperation
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

class JvmImageGenRepository(private val blobStore: RecoverableBlobStore) : ImageGenRepository {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val _config = MutableStateFlow(loadConfig())
    private val _globalAppearances = MutableStateFlow(loadAppearances(KEY_GLOBAL_APPEARANCES))
    private val _floorImages = MutableStateFlow(loadAllFloorImages())

    override val config: StateFlow<ImageGenConfig> = _config.asStateFlow()
    override val globalAppearances: StateFlow<List<CharAppearanceEntry>> = _globalAppearances.asStateFlow()
    override val floorImages: StateFlow<Map<ChatId, List<FloorImageRecord>>> = _floorImages.asStateFlow()

    override suspend fun saveConfig(config: ImageGenConfig): DomainResult<Unit> = mutex.withLock {
        safely {
            blobStore.put(KEY_CONFIG, encodeConfig(config).toString().toByteArray(Charsets.UTF_8))
            _config.value = config
        }
    }

    override suspend fun saveGlobalAppearances(entries: List<CharAppearanceEntry>): DomainResult<Unit> = mutex.withLock {
        safely {
            blobStore.put(KEY_GLOBAL_APPEARANCES, encodeAppearances(entries).toString().toByteArray(Charsets.UTF_8))
            _globalAppearances.value = entries.toList()
        }
    }

    override suspend fun saveChatAppearances(chatId: ChatId, entries: List<CharAppearanceEntry>): DomainResult<Unit> = mutex.withLock {
        safely {
            blobStore.put(chatAppearancesKey(chatId), encodeAppearances(entries).toString().toByteArray(Charsets.UTF_8))
        }
    }

    override suspend fun chatAppearances(chatId: ChatId): List<CharAppearanceEntry> = mutex.withLock {
        loadAppearances(chatAppearancesKey(chatId))
    }

    override suspend fun saveFloorImages(chatId: ChatId, records: List<FloorImageRecord>): DomainResult<Unit> = mutex.withLock {
        safely {
            val next = LinkedHashMap(_floorImages.value)
            if (records.isEmpty()) next.remove(chatId) else next[chatId] = records.toList()
            val ops = mutableListOf<BlobBatchOperation>()
            if (records.isEmpty()) {
                ops += BlobBatchOperation.delete(floorImagesKey(chatId))
            } else {
                ops += BlobBatchOperation.put(floorImagesKey(chatId), encodeFloorRecords(records).toString().toByteArray(Charsets.UTF_8))
            }
            ops += BlobBatchOperation.put(KEY_CHAT_INDEX, JsonArray(next.keys.map { JsonPrimitive(it.value) }).toString().toByteArray(Charsets.UTF_8))
            blobStore.commitBatch(ops)
            _floorImages.value = next
        }
    }

    override suspend fun deleteChat(chatId: ChatId): DomainResult<Unit> = mutex.withLock {
        safely {
            val next = LinkedHashMap(_floorImages.value)
            next.remove(chatId)
            val ops = listOf(
                BlobBatchOperation.delete(chatAppearancesKey(chatId)),
                BlobBatchOperation.delete(floorImagesKey(chatId)),
                BlobBatchOperation.put(KEY_CHAT_INDEX, JsonArray(next.keys.map { JsonPrimitive(it.value) }).toString().toByteArray(Charsets.UTF_8)),
            )
            blobStore.commitBatch(ops)
            _floorImages.value = next
        }
    }

    fun reloadFromStore() {
        _config.value = loadConfig()
        _globalAppearances.value = loadAppearances(KEY_GLOBAL_APPEARANCES)
        _floorImages.value = loadAllFloorImages()
    }

    private fun loadConfig(): ImageGenConfig = runCatching {
        blobStore.read(KEY_CONFIG)?.let { decodeConfig(json.parseToJsonElement(it.decodeToString()).jsonObject) }
    }.getOrNull() ?: ImageGenConfig()

    private fun loadAppearances(key: String): List<CharAppearanceEntry> = runCatching {
        blobStore.read(key)?.let { decodeAppearances(json.parseToJsonElement(it.decodeToString()).jsonArray) }
    }.getOrNull().orEmpty()

    private fun loadAllFloorImages(): Map<ChatId, List<FloorImageRecord>> = runCatching {
        val ids = blobStore.read(KEY_CHAT_INDEX)?.let { bytes ->
            json.parseToJsonElement(bytes.decodeToString()).jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.map(::ChatId)
        }.orEmpty()
        val result = LinkedHashMap<ChatId, List<FloorImageRecord>>()
        for (chatId in ids) {
            val records = blobStore.read(floorImagesKey(chatId))?.let { bytes ->
                runCatching { decodeFloorRecords(json.parseToJsonElement(bytes.decodeToString()).jsonArray) }.getOrNull()
            }.orEmpty()
            if (records.isNotEmpty()) result[chatId] = records
        }
        result
    }.getOrNull().orEmpty()

    private inline fun safely(block: () -> Unit): DomainResult<Unit> = try {
        block()
        DomainResult.Ok(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        DomainResult.Err(DomainError.IntegrityFailed("imagegen_storage_failed", failure.message ?: "Image generation storage failed"))
    }

    companion object {
        const val KEY_CONFIG = "imagegen-config"
        const val KEY_GLOBAL_APPEARANCES = "imagegen-global-appearances"
        const val KEY_CHAT_INDEX = "imagegen-chat-index"
        fun chatAppearancesKey(chatId: ChatId) = "imagegen-chat-appearances:${chatId.value}"
        fun floorImagesKey(chatId: ChatId) = "imagegen-floor-images:${chatId.value}"
    }
}

internal fun encodeConfig(c: ImageGenConfig): JsonObject = buildJsonObject {
    put("backend", c.backend.name)
    put("autoPlanOnReply", c.autoPlanOnReply)
    put("autoGenerateImages", c.autoGenerateImages)
    put("convertToJpg", c.convertToJpg)
    put("maxImagesPerTurn", c.maxImagesPerTurn)
    put("displaySize", c.displaySize)
    put("immersiveDisplay", c.immersiveDisplay)
    put("plannerChannelProviderId", c.plannerChannelProviderId?.value?.let(::JsonPrimitive) ?: JsonNull)
    put("plannerModelId", c.plannerModelId?.let(::JsonPrimitive) ?: JsonNull)
    put("customPlannerPrompt", c.customPlannerPrompt?.let(::JsonPrimitive) ?: JsonNull)
    put("excludedCharacterIds", JsonArray(c.excludedCharacterIds.map(::JsonPrimitive)))
    put("excludedWorldbookIds", JsonArray(c.excludedWorldbookIds.map(::JsonPrimitive)))
    put("naiEndpoints", JsonArray(c.naiEndpoints.map { e ->
        buildJsonObject {
            put("id", e.id); put("name", e.name); put("baseUrl", e.baseUrl)
            put("secretRef", e.secretRef?.let(::JsonPrimitive) ?: JsonNull); put("maxConcurrency", e.maxConcurrency)
        }
    }))
    put("naiPlans", JsonArray(c.naiPlans.map { p ->
        buildJsonObject {
            put("id", p.id); put("name", p.name); put("endpointId", p.endpointId); put("model", p.model)
            put("sampler", p.sampler); put("noiseSchedule", p.noiseSchedule); put("steps", p.steps)
            put("scale", p.scale); put("cfgRescale", p.cfgRescale); put("portraitSize", p.portraitSize)
            put("landscapeSize", p.landscapeSize); put("orientationLock", p.orientationLock)
            put("enableNaturalLanguage", p.enableNaturalLanguage)
            put("artistPresetId", p.artistPresetId?.let(::JsonPrimitive) ?: JsonNull)
            put("qualityTagsOverride", p.qualityTagsOverride?.let(::JsonPrimitive) ?: JsonNull)
            put("negativeOverride", p.negativeOverride?.let(::JsonPrimitive) ?: JsonNull)
            put("activeVibes", JsonArray(p.activeVibes.map { v -> buildJsonObject { put("vibeId", v.vibeId); put("strength", v.strength) } }))
            put("activePreciseRefs", JsonArray(p.activePreciseRefs.map { r -> buildJsonObject { put("referenceId", r.referenceId); put("strength", r.strength); put("fidelity", r.fidelity) } }))
        }
    }))
    put("artistPresets", JsonArray(c.artistPresets.map { a ->
        buildJsonObject {
            put("id", a.id); put("name", a.name); put("positiveTags", a.positiveTags)
            put("qualityTags", a.qualityTags); put("negativeTags", a.negativeTags)
            put("previewMediaId", a.previewMediaId?.let(::JsonPrimitive) ?: JsonNull)
        }
    }))
    put("vibes", JsonArray(c.vibes.map { v ->
        buildJsonObject {
            put("id", v.id); put("name", v.name); put("mediaId", v.mediaId)
            put("encodedByModel", JsonObject(v.encodedByModel.mapValues { JsonPrimitive(it.value) }))
        }
    }))
    put("preciseReferences", JsonArray(c.preciseReferences.map { r ->
        buildJsonObject {
            put("id", r.id); put("name", r.name); put("mediaId", r.mediaId); put("type", r.type.name)
            put("strength", r.strength); put("fidelity", r.fidelity)
        }
    }))
    put("comfyServers", JsonArray(c.comfyServers.map { s ->
        buildJsonObject { put("id", s.id); put("name", s.name); put("baseUrl", s.baseUrl); put("maxConcurrency", s.maxConcurrency) }
    }))
    put("webUi", buildJsonObject {
        val w = c.webUi
        put("baseUrl", w.baseUrl); put("checkpoint", w.checkpoint); put("samplerName", w.samplerName)
        put("scheduler", w.scheduler); put("steps", w.steps); put("cfgScale", w.cfgScale)
        put("width", w.width); put("height", w.height); put("negativePrompt", w.negativePrompt)
        put("enableHr", w.enableHr); put("hrScale", w.hrScale); put("hrUpscaler", w.hrUpscaler)
        put("denoisingStrength", w.denoisingStrength); put("basicAuthUser", w.basicAuthUser)
        put("basicAuthSecretRef", w.basicAuthSecretRef?.let(::JsonPrimitive) ?: JsonNull)
        put("orientationLock", w.orientationLock)
    })
    put("includeMemorySummaryInPrompt", c.includeMemorySummaryInPrompt)
    put("comfyPresets", JsonArray(c.comfyPresets.map { p ->
        buildJsonObject {
            put("id", p.id); put("name", p.name); put("serverId", p.serverId); put("kind", p.kind.name); put("mode", p.mode.name)
            put("simpleConfig", buildJsonObject {
                put("checkpoint", p.simpleConfig.checkpoint); put("vae", p.simpleConfig.vae); put("clip", p.simpleConfig.clip)
                put("lora", p.simpleConfig.lora); put("loraStrength", p.simpleConfig.loraStrength)
                put("steps", p.simpleConfig.steps); put("cfg", p.simpleConfig.cfg)
                put("sampler", p.simpleConfig.sampler); put("scheduler", p.simpleConfig.scheduler)
            })
            put("workflowJson", p.workflowJson); put("portraitSize", p.portraitSize); put("landscapeSize", p.landscapeSize)
            put("orientationLock", p.orientationLock); put("enableNaturalLanguage", p.enableNaturalLanguage)
        }
    }))
}

internal fun decodeConfig(o: JsonObject): ImageGenConfig {
    val d = ImageGenConfig()
    return ImageGenConfig(
        backend = o["backend"]?.jsonPrimitive?.contentOrNull?.let { runCatching { ImageBackendKind.valueOf(it) }.getOrNull() } ?: d.backend,
        autoPlanOnReply = o["autoPlanOnReply"]?.jsonPrimitive?.booleanOrNull ?: d.autoPlanOnReply,
        autoGenerateImages = o["autoGenerateImages"]?.jsonPrimitive?.booleanOrNull ?: d.autoGenerateImages,
        convertToJpg = o["convertToJpg"]?.jsonPrimitive?.booleanOrNull ?: d.convertToJpg,
        maxImagesPerTurn = o["maxImagesPerTurn"]?.jsonPrimitive?.intOrNull ?: d.maxImagesPerTurn,
        displaySize = o["displaySize"]?.jsonPrimitive?.contentOrNull ?: d.displaySize,
        immersiveDisplay = o["immersiveDisplay"]?.jsonPrimitive?.booleanOrNull ?: d.immersiveDisplay,
        plannerChannelProviderId = o["plannerChannelProviderId"]?.jsonPrimitive?.contentOrNull?.let(::ProviderId),
        plannerModelId = o["plannerModelId"]?.jsonPrimitive?.contentOrNull,
        customPlannerPrompt = o["customPlannerPrompt"]?.jsonPrimitive?.contentOrNull,
        excludedCharacterIds = o["excludedCharacterIds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet() ?: emptySet(),
        excludedWorldbookIds = o["excludedWorldbookIds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet() ?: emptySet(),
        naiEndpoints = o["naiEndpoints"]?.jsonArray?.mapNotNull { el ->
            val e = el as? JsonObject ?: return@mapNotNull null
            NaiEndpoint(e.str("id") ?: return@mapNotNull null, e.str("name").orEmpty(), e.str("baseUrl").orEmpty(), e.str("secretRef"), e.int("maxConcurrency") ?: 1)
        } ?: d.naiEndpoints,
        naiPlans = o["naiPlans"]?.jsonArray?.mapNotNull { el ->
            val p = el as? JsonObject ?: return@mapNotNull null
            NaiPlan(
                p.str("id") ?: return@mapNotNull null, p.str("name").orEmpty(), p.str("endpointId").orEmpty(),
                p.str("model") ?: "nai-diffusion-4-5-full", p.str("sampler") ?: "k_euler_ancestral",
                p.str("noiseSchedule") ?: "karras", p.int("steps") ?: 28, p.dbl("scale") ?: 5.0,
                p.dbl("cfgRescale") ?: 0.0, p.str("portraitSize") ?: "832x1216", p.str("landscapeSize") ?: "1216x832",
                p.bool("orientationLock"), p.bool("enableNaturalLanguage"),
                p.str("artistPresetId"), p.str("qualityTagsOverride"), p.str("negativeOverride"),
                p["activeVibes"]?.jsonArray?.mapNotNull { v -> (v as? JsonObject)?.let { NaiVibeRef(it.str("vibeId") ?: return@let null, it.dbl("strength") ?: 0.6) } }.orEmpty(),
                p["activePreciseRefs"]?.jsonArray?.mapNotNull { r -> (r as? JsonObject)?.let { NaiPreciseRefConfig(it.str("referenceId") ?: return@let null, it.dbl("strength") ?: 0.6, it.dbl("fidelity") ?: 0.6) } }.orEmpty(),
            )
        }.orEmpty(),
        artistPresets = o["artistPresets"]?.jsonArray?.mapNotNull { el ->
            val a = el as? JsonObject ?: return@mapNotNull null
            ArtistPreset(a.str("id") ?: return@mapNotNull null, a.str("name").orEmpty(), a.str("positiveTags").orEmpty(), a.str("qualityTags").orEmpty(), a.str("negativeTags").orEmpty(), a.str("previewMediaId"))
        }.orEmpty(),
        vibes = o["vibes"]?.jsonArray?.mapNotNull { el ->
            val v = el as? JsonObject ?: return@mapNotNull null
            NaiVibeItem(v.str("id") ?: return@mapNotNull null, v.str("name").orEmpty(), v.str("mediaId").orEmpty(), v["encodedByModel"]?.jsonObject?.mapNotNull { (k, mv) -> mv.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty())
        }.orEmpty(),
        preciseReferences = o["preciseReferences"]?.jsonArray?.mapNotNull { el ->
            val r = el as? JsonObject ?: return@mapNotNull null
            NaiPreciseRefItem(r.str("id") ?: return@mapNotNull null, r.str("name").orEmpty(), r.str("mediaId").orEmpty(), r.str("type")?.let { runCatching { PreciseReferenceType.valueOf(it) }.getOrNull() } ?: PreciseReferenceType.CHARACTER, r.dbl("strength") ?: 0.6, r.dbl("fidelity") ?: 0.6)
        }.orEmpty(),
        comfyServers = o["comfyServers"]?.jsonArray?.mapNotNull { el ->
            val s = el as? JsonObject ?: return@mapNotNull null
            ComfyServer(s.str("id") ?: return@mapNotNull null, s.str("name").orEmpty(), s.str("baseUrl").orEmpty(), s.int("maxConcurrency") ?: 1)
        }.orEmpty(),
        includeMemorySummaryInPrompt = o["includeMemorySummaryInPrompt"]?.jsonPrimitive?.booleanOrNull ?: d.includeMemorySummaryInPrompt,
        webUi = (o["webUi"] as? JsonObject)?.let { w ->
            val wd = WebUiConfig()
            WebUiConfig(
                baseUrl = w.str("baseUrl") ?: wd.baseUrl, checkpoint = w.str("checkpoint") ?: "",
                samplerName = w.str("samplerName") ?: wd.samplerName, scheduler = w.str("scheduler") ?: wd.scheduler,
                steps = w.int("steps") ?: wd.steps, cfgScale = w.dbl("cfgScale") ?: wd.cfgScale,
                width = w.int("width") ?: wd.width, height = w.int("height") ?: wd.height,
                negativePrompt = w.str("negativePrompt") ?: "", enableHr = w.bool("enableHr"),
                hrScale = w.dbl("hrScale") ?: wd.hrScale, hrUpscaler = w.str("hrUpscaler") ?: wd.hrUpscaler,
                denoisingStrength = w.dbl("denoisingStrength") ?: wd.denoisingStrength,
                basicAuthUser = w.str("basicAuthUser") ?: "", basicAuthSecretRef = w.str("basicAuthSecretRef"),
                orientationLock = w.bool("orientationLock"),
            )
        } ?: d.webUi,
        comfyPresets = o["comfyPresets"]?.jsonArray?.mapNotNull { el ->
            val p = el as? JsonObject ?: return@mapNotNull null
            val sc = p["simpleConfig"] as? JsonObject
            ComfyPreset(
                p.str("id") ?: return@mapNotNull null, p.str("name").orEmpty(), p.str("serverId").orEmpty(),
                p.str("kind")?.let { runCatching { ComfyPresetKind.valueOf(it) }.getOrNull() } ?: ComfyPresetKind.ILLUSTRATION,
                p.str("mode")?.let { runCatching { ComfyPresetMode.valueOf(it) }.getOrNull() } ?: ComfyPresetMode.SIMPLE,
                ComfySimpleConfig(sc?.str("checkpoint").orEmpty(), sc?.str("vae").orEmpty(), sc?.str("clip").orEmpty(), sc?.str("lora").orEmpty(), sc?.dbl("loraStrength") ?: 1.0, sc?.int("steps") ?: 20, sc?.dbl("cfg") ?: 7.0, sc?.str("sampler") ?: "euler", sc?.str("scheduler") ?: "normal"),
                p.str("workflowJson") ?: "{}", p.str("portraitSize") ?: "832x1216", p.str("landscapeSize") ?: "1216x832",
                p.bool("orientationLock"), p.bool("enableNaturalLanguage"),
            )
        }.orEmpty(),
    )
}

internal fun encodeAppearances(entries: List<CharAppearanceEntry>): JsonArray = JsonArray(entries.map { e ->
    buildJsonObject {
        put("id", e.id); put("name", e.name); put("scope", e.scope); put("fandom", e.fandom); put("sex", e.sex)
        put("hair", e.hair); put("eyes", e.eyes); put("skin", e.skin); put("body", e.body); put("extra", e.extra)
        put("outfit", e.outfit); put("raw", e.raw); put("nl", e.nl); put("source", e.source.name); put("locked", e.locked)
        put("history", JsonArray(e.history.map { h ->
            buildJsonObject {
                put("atEpochMs", h.atEpochMs); put("reason", h.reason)
                put("before", JsonObject(h.before.mapValues { JsonPrimitive(it.value) }))
                put("after", JsonObject(h.after.mapValues { JsonPrimitive(it.value) }))
            }
        }))
    }
})

internal fun decodeAppearances(arr: JsonArray): List<CharAppearanceEntry> = arr.mapNotNull { el ->
    val e = el as? JsonObject ?: return@mapNotNull null
    CharAppearanceEntry(
        e.str("id") ?: return@mapNotNull null, e.str("name").orEmpty(), e.str("scope").orEmpty(),
        e.str("fandom").orEmpty(), e.str("sex").orEmpty(), e.str("hair").orEmpty(), e.str("eyes").orEmpty(),
        e.str("skin").orEmpty(), e.str("body").orEmpty(), e.str("extra").orEmpty(), e.str("outfit").orEmpty(),
        e.str("raw").orEmpty(), e.str("nl").orEmpty(),
        e.str("source")?.let { runCatching { AppearanceSource.valueOf(it) }.getOrNull() } ?: AppearanceSource.MANUAL,
        e.bool("locked"),
        e["history"]?.jsonArray?.mapNotNull { hel ->
            val h = hel as? JsonObject ?: return@mapNotNull null
            CharAppearanceChange(
                h["atEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                h.str("reason").orEmpty(),
                h["before"]?.jsonObject?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty(),
                h["after"]?.jsonObject?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty(),
            )
        }.orEmpty(),
    )
}

internal fun encodeFloorRecords(records: List<FloorImageRecord>): JsonArray = JsonArray(records.map { r ->
    buildJsonObject {
        put("id", r.id); put("chatId", r.chatId.value); put("messageId", r.messageId.value); put("swipeIndex", r.swipeIndex)
        put("prompt", r.prompt); put("nl", r.nl); put("negative", r.negative)
        put("characters", JsonArray(r.characters.map { c -> buildJsonObject { put("characterName", c.characterName); put("tag", c.tag); put("nl", c.nl) } }))
        put("orientation", r.orientation.name); put("seed", r.seed); put("status", r.status.name)
        put("mediaId", r.mediaId?.let(::JsonPrimitive) ?: JsonNull)
        put("errorMessage", r.errorMessage?.let(::JsonPrimitive) ?: JsonNull)
        put("meta", r.meta?.let { m ->
            buildJsonObject {
                put("backend", m.backend.name); put("model", m.model)
                put("artistPresetId", m.artistPresetId?.let(::JsonPrimitive) ?: JsonNull)
                put("vibeIds", JsonArray(m.vibeIds.map(::JsonPrimitive)))
                put("sampler", m.sampler); put("steps", m.steps); put("scale", m.scale)
                put("extras", JsonObject(m.extras.mapValues { JsonPrimitive(it.value) }))
            }
        } ?: JsonNull)
        put("createdAtEpochMs", r.createdAtEpochMs)
        put("anchorExcerpt", r.anchorExcerpt?.let(::JsonPrimitive) ?: JsonNull)
        put("anchorOffset", r.anchorOffset?.let(::JsonPrimitive) ?: JsonNull)
        put("missingMedia", r.missingMedia)
        r.comicLayout?.let { cl -> put("comicLayout", encodeComicLayout(cl)) }
    }
})

internal fun decodeFloorRecords(arr: JsonArray): List<FloorImageRecord> = arr.mapNotNull { el ->
    val r = el as? JsonObject ?: return@mapNotNull null
    val meta = (r["meta"] as? JsonObject)?.let { m ->
        ImageGenMeta(
            m.str("backend")?.let { runCatching { ImageBackendKind.valueOf(it) }.getOrNull() } ?: ImageBackendKind.NAI,
            m.str("model").orEmpty(), m.str("artistPresetId"),
            m["vibeIds"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            m.str("sampler").orEmpty(), m.int("steps") ?: 0, m.dbl("scale") ?: 0.0,
            m["extras"]?.jsonObject?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }?.toMap().orEmpty(),
        )
    }
    FloorImageRecord(
        r.str("id") ?: return@mapNotNull null,
        ChatId(r.str("chatId") ?: return@mapNotNull null),
        MessageId(r.str("messageId") ?: return@mapNotNull null),
        r.int("swipeIndex") ?: 0,
        r.str("prompt").orEmpty(), r.str("nl").orEmpty(), r.str("negative").orEmpty(),
        r["characters"]?.jsonArray?.mapNotNull { cel -> (cel as? JsonObject)?.let { ImageCharacterPrompt(it.str("characterName").orEmpty(), it.str("tag").orEmpty(), it.str("nl").orEmpty()) } }.orEmpty(),
        r.str("orientation")?.let { runCatching { ImageOrientation.valueOf(it) }.getOrNull() } ?: ImageOrientation.PORTRAIT,
        r["seed"]?.jsonPrimitive?.longOrNull ?: 0L,
        r.str("status")?.let { runCatching { ImageRecordStatus.valueOf(it) }.getOrNull() } ?: ImageRecordStatus.QUEUED,
        r.str("mediaId"), r.str("errorMessage"), meta, r["createdAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
        r.str("anchorExcerpt"), r.int("anchorOffset"), r.bool("missingMedia"),
        (r["comicLayout"] as? JsonObject)?.let(::decodeComicLayout),
    )
}

private fun encodeComicLayout(cl: ComicLayout): JsonObject = buildJsonObject {
    put("summary", cl.summary)
    put("rows", cl.rows)
    put("cols", cl.cols)
    val itemObjects = cl.items.map { item ->
        buildJsonObject {
            put("label", item.label)
            put("caption", item.caption)
            put("text", item.text)
            put("name", item.name)
            put("bbox", JsonArray(item.bbox.map { JsonPrimitive(it) }))
            put("weight", item.weight)
            put("prompt", item.prompt)
        }
    }
    put("items", JsonArray(itemObjects))
}

private fun decodeComicLayout(obj: JsonObject): ComicLayout {
    val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        ComicItem(
            o.str("label") ?: "panel", o.str("caption").orEmpty(),
            (o["bbox"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty(),
            o.str("text").orEmpty(), o.str("name").orEmpty(), o.dbl("weight") ?: 1.0, o.str("prompt").orEmpty(),
        )
    }
    return ComicLayout(obj.str("summary").orEmpty(), items, obj.int("rows") ?: 0, obj.int("cols") ?: 0)
}

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
private fun JsonObject.dbl(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull
private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull ?: false
