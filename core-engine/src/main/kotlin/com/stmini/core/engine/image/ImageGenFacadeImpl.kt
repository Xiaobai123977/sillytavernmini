package com.stmini.core.engine.image

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** Non-blocking hook called by ChatFacadeImpl on assistant reply completion and chat deletion. */
interface ChatImageHook {
    suspend fun onAssistantReply(chatId: ChatId, message: ChatMessage)
    suspend fun onChatDeleted(chatId: ChatId)
}

class ImageGenFacadeImpl(
    private val repository: ImageGenRepository,
    private val client: ImageGenClient,
    private val resolver: ModelConfigResolver,
    private val llm: LlmClient,
    private val mediaStore: MediaAttachmentStore,
    private val clock: Clock,
    private val ids: IdGenerator,
    private val planner: ImagePromptPlanner = ImagePromptPlanner(),
    private val transcoder: ImagePlatformTranscoder? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val randomSeed: () -> Long = { Random.nextLong(1L, 1L shl 53) },
    private val memorySummaryProvider: (suspend (ChatId) -> String)? = null,
) : ImageGenFacade, ChatImageHook {
    override val config: StateFlow<ImageGenConfig> = repository.config
    override val globalAppearances: StateFlow<List<CharAppearanceEntry>> = repository.globalAppearances
    override val floorImages: StateFlow<Map<ChatId, List<FloorImageRecord>>> = repository.floorImages

    private val recordMutex = Mutex()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val comicLayouts = ConcurrentHashMap<String, ComicLayout>()

    override suspend fun saveConfig(config: ImageGenConfig): DomainResult<Unit> = repository.saveConfig(config)

    override suspend fun onAssistantReply(chatId: ChatId, message: ChatMessage) {
        val current = config.value
        if (!current.autoPlanOnReply) return
        val planned = plan(chatId, message.id, message.text, manual = false, swipeIndex = message.activeSwipeIndex)
        if (planned is DomainResult.Ok && current.autoGenerateImages) {
            for (record in planned.value) {
                scope.launch { generate(record.id) }
            }
        }
    }

    override suspend fun onChatDeleted(chatId: ChatId) {
        deleteChat(chatId)
    }

    override suspend fun plan(chatId: ChatId, messageId: MessageId, reply: String, manual: Boolean, swipeIndex: Int): DomainResult<List<FloorImageRecord>> =
        planInternal(chatId, messageId, reply, selectedExcerpt = null, extraHint = "", manual = manual, swipeIndex = swipeIndex)

    override suspend fun planFocusedExcerpt(
        chatId: ChatId,
        messageId: MessageId,
        fullMessageText: String,
        selectedExcerpt: String,
        extraHint: String,
    ): DomainResult<List<FloorImageRecord>> {
        if (fullMessageText.isBlank() && selectedExcerpt.isBlank()) return DomainResult.Ok(emptyList())
        return planInternal(chatId, messageId, fullMessageText, selectedExcerpt.trim(), extraHint, manual = true, swipeIndex = 0)
    }

    private suspend fun planInternal(
        chatId: ChatId,
        messageId: MessageId,
        reply: String,
        selectedExcerpt: String?,
        extraHint: String,
        manual: Boolean,
        swipeIndex: Int,
    ): DomainResult<List<FloorImageRecord>> {
        val currentConfig = config.value
        if (!manual && !currentConfig.autoPlanOnReply) return DomainResult.Ok(emptyList())
        if (reply.isBlank()) return DomainResult.Ok(emptyList())
        val nlEnabled = isNaturalLanguageEnabled(currentConfig)
        val global = repository.globalAppearances.value
        val chatEntries = repository.chatAppearances(chatId)
        val library = planner.buildLibraryText(global, chatEntries)
        val systemPrompt = planner.renderTemplate(currentConfig.customPlannerPrompt?.takeIf(String::isNotBlank) ?: DEFAULT_PLANNER_PROMPT, nlEnabled)
        val memoryBlock = resolveMemoryBlock(chatId, currentConfig)
        val userPrompt = if (selectedExcerpt != null) {
            planner.buildFocusedExcerptUserPrompt(reply, selectedExcerpt, extraHint, library, memoryBlock)
        } else {
            buildString {
                if (library.isNotBlank()) {
                    appendLine("Character appearance library:")
                    appendLine(library)
                    appendLine()
                }
                if (memoryBlock.isNotBlank()) { appendLine(memoryBlock.trim()); appendLine() }
                appendLine("Story excerpt:")
                append(reply)
            }
        }
        val raw = when (val llmResult = runPlannerLlm(chatId, currentConfig, systemPrompt, userPrompt)) {
            is DomainResult.Err -> return llmResult
            is DomainResult.Ok -> llmResult.value
        }
        val parsed = planner.parse(raw) ?: return DomainResult.Err(DomainError.Validation("image_plan_parse_failed", "Could not parse planner JSON: ${raw.take(200)}"))
        val updatedChatEntries = applyAppearanceChanges(chatId, global, chatEntries, parsed.changes)
        if (updatedChatEntries != chatEntries) {
            val saved = repository.saveChatAppearances(chatId, updatedChatEntries)
            if (saved is DomainResult.Err) return saved
        }
        val fallbackMap = buildFallbackTagMap(global, updatedChatEntries)
        val comic = parsed.comic?.let(::parseComicLayout)
        val maxImages = currentConfig.maxImagesPerTurn.coerceAtLeast(1)
        val records = mutableListOf<FloorImageRecord>()
        val focusText = selectedExcerpt?.takeIf(String::isNotBlank)
        val anchorOffset = focusText?.let { excerpt -> reply.indexOf(excerpt).takeIf { idx -> idx >= 0 } }
        if (comic != null && (isComicMode(currentConfig) || parsed.images.isEmpty())) {
            val recordId = ids.nextId("img")
            comicLayouts[recordId] = comic
            records += FloorImageRecord(
                id = recordId, chatId = chatId, messageId = messageId, swipeIndex = swipeIndex,
                prompt = comic.summary, orientation = ImageOrientation.PORTRAIT,
                seed = randomSeed(), status = ImageRecordStatus.QUEUED,
                createdAtEpochMs = clock.nowEpochMs(),
                anchorExcerpt = focusText, anchorOffset = anchorOffset,
                comicLayout = comic,
            )
        } else {
            for (item in parsed.images.take(maxImages)) {
                val prompt = planner.replaceCharacterFallback(item.tag, fallbackMap)
                val nl = planner.replaceCharacterFallback(item.nl, fallbackMap)
                val characters = item.characters.map { (name, tag) ->
                    ImageCharacterPrompt(name, planner.replaceCharacterFallback(tag, fallbackMap))
                }
                val orientation = resolveOrientation(currentConfig, item.size)
                records += FloorImageRecord(
                    id = ids.nextId("img"), chatId = chatId, messageId = messageId, swipeIndex = swipeIndex,
                    prompt = prompt, nl = nl, negative = item.negative, characters = characters,
                    orientation = orientation, seed = randomSeed(),
                    status = ImageRecordStatus.QUEUED, createdAtEpochMs = clock.nowEpochMs(),
                    anchorExcerpt = focusText, anchorOffset = anchorOffset,
                    comicLayout = item.comicLayout,
                )
            }
        }
        if (records.isEmpty()) return DomainResult.Ok(emptyList())
        recordMutex.withLock {
            val existing = repository.floorImages.value[chatId].orEmpty()
            val save = repository.saveFloorImages(chatId, existing + records)
            if (save is DomainResult.Err) return save
        }
        return DomainResult.Ok(records)
    }

    override suspend fun generate(recordId: String): DomainResult<FloorImageRecord> {
        val located = findRecord(recordId) ?: return DomainResult.Err(DomainError.NotFound("floor_image", recordId, "Image record not found"))
        val (chatId, record) = located
        val currentConfig = config.value
        val job = currentCoroutineContext().job
        activeJobs.put(recordId, job)?.cancel(CancellationException("Superseded by new generation"))
        updateRecord(chatId, record.copy(status = ImageRecordStatus.GENERATING, errorMessage = null))
        return try {
            val request = ImageGenRequest(
                config = currentConfig, prompt = record.prompt, nl = record.nl, negative = record.negative,
                characters = record.characters, orientation = record.orientation,
                seed = if (record.seed > 0L) record.seed else randomSeed(),
                comicLayout = comicLayouts[recordId] ?: record.comicLayout,
            )
            when (val generated = client.generate(request)) {
                is DomainResult.Err -> {
                    val failed = record.copy(status = ImageRecordStatus.FAILED, errorMessage = generated.error.message)
                    updateRecord(chatId, failed)
                    generated
                }
                is DomainResult.Ok -> {
                    val rawBytes = generated.value.bytes
                    val finalBytes = if (currentConfig.convertToJpg && transcoder != null) {
                        transcoder.decodeAndEncodeJpeg(rawBytes, 4096, 16 * 1024 * 1024, listOf(90, 82))?.copyBytes() ?: rawBytes
                    } else rawBytes
                    val mediaId = ids.nextId("img_media")
                    when (val stored = mediaStore.put(mediaId, finalBytes)) {
                        is DomainResult.Err -> {
                            val failed = record.copy(status = ImageRecordStatus.FAILED, errorMessage = stored.error.message)
                            updateRecord(chatId, failed)
                            return stored
                        }
                        is DomainResult.Ok -> Unit
                    }
                    record.mediaId?.let { oldId -> runCatching { mediaStore.delete(oldId) } }
                    val ready = record.copy(
                        seed = generated.value.seed ?: request.seed,
                        status = ImageRecordStatus.READY,
                        mediaId = mediaId,
                        errorMessage = null,
                        meta = buildMeta(currentConfig),
                        missingMedia = false,
                    )
                    updateRecord(chatId, ready)
                    DomainResult.Ok(ready)
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                updateRecord(chatId, record.copy(status = ImageRecordStatus.CANCELLED, errorMessage = null))
            }
            throw cancelled
        } finally {
            activeJobs.remove(recordId, job)
        }
    }

    override suspend fun regenerate(recordId: String): DomainResult<FloorImageRecord> {
        val located = findRecord(recordId) ?: return DomainResult.Err(DomainError.NotFound("floor_image", recordId, "Image record not found"))
        val (chatId, record) = located
        updateRecord(chatId, record.copy(seed = randomSeed(), status = ImageRecordStatus.QUEUED, errorMessage = null))
        return generate(recordId)
    }

    override suspend fun editAndRegenerate(recordId: String, prompt: String, nl: String): DomainResult<FloorImageRecord> {
        val located = findRecord(recordId) ?: return DomainResult.Err(DomainError.NotFound("floor_image", recordId, "Image record not found"))
        val (chatId, record) = located
        updateRecord(chatId, record.copy(prompt = prompt, nl = nl, seed = randomSeed(), status = ImageRecordStatus.QUEUED, errorMessage = null))
        return generate(recordId)
    }

    override suspend fun rewritePrompt(recordId: String): DomainResult<FloorImageRecord> {
        val located = findRecord(recordId) ?: return DomainResult.Err(DomainError.NotFound("floor_image", recordId, "Image record not found"))
        val (chatId, record) = located
        val currentConfig = config.value
        val nlEnabled = isNaturalLanguageEnabled(currentConfig)
        val global = repository.globalAppearances.value
        val chatEntries = repository.chatAppearances(chatId)
        val library = planner.buildLibraryText(global, chatEntries)
        val systemPrompt = planner.renderTemplate(REWRITE_PROMPT, nlEnabled)
        val userPrompt = buildString {
            if (library.isNotBlank()) { appendLine("Character appearance library:"); appendLine(library); appendLine() }
            appendLine("Current prompt: ${record.prompt}")
            if (record.nl.isNotBlank()) appendLine("Current nl: ${record.nl}")
        }
        val raw = when (val llmResult = runPlannerLlm(chatId, currentConfig, systemPrompt, userPrompt)) {
            is DomainResult.Err -> return llmResult
            is DomainResult.Ok -> llmResult.value
        }
        val first = planner.parse(raw)?.images?.firstOrNull()
            ?: return DomainResult.Err(DomainError.Validation("image_rewrite_parse_failed", "Could not parse rewritten prompt"))
        val fallbackMap = buildFallbackTagMap(global, chatEntries)
        val updated = record.copy(
            prompt = planner.replaceCharacterFallback(first.tag, fallbackMap),
            nl = planner.replaceCharacterFallback(first.nl, fallbackMap),
            negative = first.negative.ifBlank { record.negative },
            seed = randomSeed(),
            status = ImageRecordStatus.QUEUED,
            errorMessage = null,
        )
        updateRecord(chatId, updated)
        return generate(recordId)
    }

    override suspend fun cancel(recordId: String): DomainResult<Unit> {
        activeJobs.remove(recordId)?.cancel(CancellationException("Cancelled by user"))
        findRecord(recordId)?.let { (chatId, record) ->
            if (record.status == ImageRecordStatus.QUEUED || record.status == ImageRecordStatus.GENERATING) {
                updateRecord(chatId, record.copy(status = ImageRecordStatus.CANCELLED, errorMessage = null))
            }
        }
        return DomainResult.Ok(Unit)
    }

    override suspend fun deleteFloorImage(chatId: ChatId, recordId: String): DomainResult<Unit> = recordMutex.withLock {
        val list = repository.floorImages.value[chatId].orEmpty()
        val target = list.firstOrNull { it.id == recordId }
            ?: return@withLock DomainResult.Err(DomainError.NotFound("floor_image", recordId, "Image record not found"))
        activeJobs.remove(recordId)?.cancel(CancellationException("Image deleted by user"))
        comicLayouts.remove(recordId)
        target.mediaId?.let { mediaId -> runCatching { mediaStore.delete(mediaId) } }
        repository.saveFloorImages(chatId, list.filterNot { it.id == recordId })
    }

    override suspend fun deleteChat(chatId: ChatId): DomainResult<Unit> {
        val records = repository.floorImages.value[chatId].orEmpty()
        records.forEach { rec ->
            activeJobs.remove(rec.id)?.cancel(CancellationException("Chat deleted"))
            comicLayouts.remove(rec.id)
            rec.mediaId?.let { mediaId -> runCatching { mediaStore.delete(mediaId) } }
        }
        return repository.deleteChat(chatId)
    }

    override suspend fun rollbackAppearance(chatId: ChatId, entryId: String, historyIndex: Int): DomainResult<CharAppearanceEntry> {
        val entries = repository.chatAppearances(chatId).toMutableList()
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx < 0) return DomainResult.Err(DomainError.NotFound("char_appearance", entryId, "Appearance entry not found"))
        val entry = entries[idx]
        val change = entry.history.getOrNull(historyIndex)
            ?: return DomainResult.Err(DomainError.Validation("invalid_history_index", "History index $historyIndex is out of range"))
        val restored = applyFieldMap(entry, change.before).copy(
            history = (entry.history + CharAppearanceChange(clock.nowEpochMs(), "rollback", currentFieldMap(entry), change.before)).takeLast(HISTORY_CAP),
        )
        entries[idx] = restored
        val saved = repository.saveChatAppearances(chatId, entries)
        return when (saved) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> DomainResult.Ok(restored)
        }
    }

    override suspend fun relocateFloorAnchors(chatId: ChatId, messageId: MessageId, updatedText: String): DomainResult<List<FloorImageRecord>> = recordMutex.withLock {
        val list = repository.floorImages.value[chatId].orEmpty()
        val matching = list.filter { it.messageId == messageId && !it.anchorExcerpt.isNullOrBlank() }
        if (matching.isEmpty()) return@withLock DomainResult.Ok(emptyList())
        val relocatedById = BaiBaiImageParityHelpers.relocateAnchors(updatedText, matching).associateBy { it.id }
        val updatedList = list.map { rec -> relocatedById[rec.id] ?: rec }
        val saved = repository.saveFloorImages(chatId, updatedList)
        if (saved is DomainResult.Err) return@withLock saved
        DomainResult.Ok(matching.map { relocatedById.getValue(it.id) })
    }

    override suspend fun scanMissingMedia(chatId: ChatId): DomainResult<MissingImageMediaReport> {
        val list = repository.floorImages.value[chatId].orEmpty()
        val missingIds = mutableSetOf<String>()
        val seenMediaIds = mutableSetOf<String>()
        for (rec in list) {
            val mediaId = rec.mediaId
            if (rec.status == ImageRecordStatus.READY || !mediaId.isNullOrBlank()) {
                val exists = if (mediaId.isNullOrBlank()) false else {
                    seenMediaIds.add(mediaId)
                    when (val fetched = mediaStore.get(mediaId)) {
                        is DomainResult.Err -> false
                        is DomainResult.Ok -> fetched.value?.isNotEmpty() == true
                    }
                }
                if (!exists) missingIds.add(rec.id)
            }
        }
        val missingRecords = mutableListOf<FloorImageRecord>()
        val updated = list.map { rec ->
            val isMissing = rec.id in missingIds
            val next = if (rec.missingMedia != isMissing) rec.copy(missingMedia = isMissing) else rec
            if (isMissing) missingRecords += next
            next
        }
        if (updated != list) {
            val saved = repository.saveFloorImages(chatId, updated)
            if (saved is DomainResult.Err) return saved
        }
        return DomainResult.Ok(MissingImageMediaReport(chatId, missingRecords, list.size))
    }

    override suspend fun saveComicLayout(recordId: String, layout: ComicLayout): DomainResult<Unit> {
        val located = findRecord(recordId) ?: return DomainResult.Err(DomainError.NotFound("floor_image", recordId, "Image record not found"))
        val (chatId, record) = located
        val normalized = BaiBaiImageParityHelpers.normalizeComicLayout(layout)
        comicLayouts[recordId] = normalized
        updateRecord(chatId, record.copy(comicLayout = normalized, prompt = normalized.summary.ifBlank { record.prompt }))
        return DomainResult.Ok(Unit)
    }

    suspend fun saveGlobalAppearances(entries: List<CharAppearanceEntry>): DomainResult<Unit> = repository.saveGlobalAppearances(entries)
    suspend fun chatAppearances(chatId: ChatId): List<CharAppearanceEntry> = repository.chatAppearances(chatId)
    suspend fun saveChatAppearances(chatId: ChatId, entries: List<CharAppearanceEntry>): DomainResult<Unit> = repository.saveChatAppearances(chatId, entries)

    private suspend fun runPlannerLlm(chatId: ChatId, cfg: ImageGenConfig, system: String, user: String): DomainResult<String> {
        val plan = when (val resolved = resolver.resolvePlan(PlanResolveRequest(sessionKey = "imagegen:${chatId.value}", preferredPoolEntryId = cfg.plannerModelId?.takeIf(String::isNotBlank)?.let(::PoolEntryId)))) {
            is DomainResult.Err -> return resolved
            is DomainResult.Ok -> resolved.value
        }
        if (plan.status != PlanStatus.READY) {
            return DomainResult.Err(DomainError.Validation("planner_model_unavailable", plan.diagnosticMessage ?: "No configured LLM model for image planning"))
        }
        val output = StringBuilder()
        var failure: DomainError? = null
        llm.stream(
            plan,
            LlmRequest.of(
                "imagegen:${chatId.value}",
                listOf(LlmMessage("system", system), LlmMessage("user", user)),
                SamplingConfig.of(temperature = 0.4, maxOutputTokens = 2048),
                stream = false,
            ),
        ).collect { event ->
            when (event) {
                is LlmStreamEvent.TextDelta -> output.append(event.text)
                is LlmStreamEvent.StructuredOutputDelta -> output.append(event.payload)
                is LlmStreamEvent.Failed -> failure = event.error
                else -> Unit
            }
        }
        failure?.let { return DomainResult.Err(it) }
        return DomainResult.Ok(output.toString())
    }

    private fun applyAppearanceChanges(
        chatId: ChatId,
        global: List<CharAppearanceEntry>,
        existing: List<CharAppearanceEntry>,
        changes: List<ImagePromptPlanner.AppearanceChange>,
    ): List<CharAppearanceEntry> {
        if (changes.isEmpty()) return existing
        val chatNames = existing.map { it.name.lowercase() }.toSet()
        val lockedGlobalNames = global.map { it.name.lowercase() }.filterNot { it in chatNames }.toSet()
        val result = existing.toMutableList()
        for (change in changes) {
            val key = change.name.trim().lowercase()
            if (key.isEmpty() || key in lockedGlobalNames) continue
            val idx = result.indexOfFirst { it.name.equals(change.name, ignoreCase = true) }
            if (idx >= 0) {
                val old = result[idx]
                if (old.locked) continue
                val before = currentFieldMap(old)
                val updated = applyFieldMap(old, change.fields)
                val after = currentFieldMap(updated)
                if (before != after) {
                    result[idx] = updated.copy(history = (old.history + CharAppearanceChange(clock.nowEpochMs(), "ai", before, after)).takeLast(HISTORY_CAP))
                }
            } else {
                val created = applyFieldMap(
                    CharAppearanceEntry(ids.nextId("char_app"), change.name.trim(), "chat:${chatId.value}", source = AppearanceSource.AI),
                    change.fields,
                )
                result += created.copy(history = listOf(CharAppearanceChange(clock.nowEpochMs(), "new", emptyMap(), currentFieldMap(created))))
            }
        }
        return result
    }

    private fun buildFallbackTagMap(global: List<CharAppearanceEntry>, chat: List<CharAppearanceEntry>): Map<String, String> {
        val merged = LinkedHashMap<String, CharAppearanceEntry>()
        global.forEach { merged[it.name.lowercase()] = it }
        chat.forEach { merged[it.name.lowercase()] = it }
        return merged.values.associate { e ->
            val tags = e.raw.ifBlank { listOf(e.fandom, e.sex, e.hair, e.eyes, e.skin, e.body, e.extra, e.outfit).filter(String::isNotBlank).joinToString(", ") }
            e.name to tags
        }
    }

    private fun findRecord(recordId: String): Pair<ChatId, FloorImageRecord>? {
        for ((chatId, list) in repository.floorImages.value) {
            list.firstOrNull { it.id == recordId }?.let { return chatId to it }
        }
        return null
    }

    private suspend fun updateRecord(chatId: ChatId, updated: FloorImageRecord) = recordMutex.withLock {
        val list = repository.floorImages.value[chatId].orEmpty().toMutableList()
        val idx = list.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            list[idx] = updated
            repository.saveFloorImages(chatId, list)
        }
    }

    private suspend fun resolveMemoryBlock(chatId: ChatId, cfg: ImageGenConfig): String {
        if (!cfg.includeMemorySummaryInPrompt) return ""
        val provider = memorySummaryProvider ?: return ""
        val summary = try {
            provider(chatId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return planner.buildMemoryContextBlock(summary)
    }

    private fun isNaturalLanguageEnabled(cfg: ImageGenConfig): Boolean = when (cfg.backend) {
        ImageBackendKind.NAI -> cfg.naiPlans.firstOrNull()?.enableNaturalLanguage == true
        ImageBackendKind.COMFYUI -> cfg.comfyPresets.firstOrNull()?.enableNaturalLanguage == true
        ImageBackendKind.WEBUI -> false
    }

    private fun isComicMode(cfg: ImageGenConfig): Boolean =
        cfg.backend == ImageBackendKind.COMFYUI && cfg.comfyPresets.firstOrNull()?.kind == ComfyPresetKind.COMIC

    private fun resolveOrientation(cfg: ImageGenConfig, sizeHint: String?): ImageOrientation {
        val locked = when (cfg.backend) {
            ImageBackendKind.NAI -> cfg.naiPlans.firstOrNull()?.orientationLock == true
            ImageBackendKind.COMFYUI -> cfg.comfyPresets.firstOrNull()?.orientationLock == true
            ImageBackendKind.WEBUI -> cfg.webUi.orientationLock
        }
        if (locked) return ImageOrientation.PORTRAIT
        return if (sizeHint?.lowercase() in setOf("landscape", "wide", "horizontal")) ImageOrientation.LANDSCAPE else ImageOrientation.PORTRAIT
    }

    private fun buildMeta(cfg: ImageGenConfig): ImageGenMeta = when (cfg.backend) {
        ImageBackendKind.NAI -> {
            val plan = cfg.naiPlans.firstOrNull()
            ImageGenMeta(ImageBackendKind.NAI, plan?.model.orEmpty(), plan?.artistPresetId, plan?.activeVibes?.map { it.vibeId }.orEmpty(), plan?.sampler.orEmpty(), plan?.steps ?: 0, plan?.scale ?: 0.0)
        }
        ImageBackendKind.COMFYUI -> {
            val preset = cfg.comfyPresets.firstOrNull()
            ImageGenMeta(ImageBackendKind.COMFYUI, preset?.name.orEmpty(), sampler = preset?.simpleConfig?.sampler.orEmpty(), steps = preset?.simpleConfig?.steps ?: 0, scale = preset?.simpleConfig?.cfg ?: 0.0)
        }
        ImageBackendKind.WEBUI -> ImageGenMeta(
            ImageBackendKind.WEBUI, cfg.webUi.checkpoint.ifBlank { "WebUI" },
            sampler = cfg.webUi.samplerName, steps = cfg.webUi.steps, scale = cfg.webUi.cfgScale,
        )
    }

    private fun parseComicLayout(el: kotlinx.serialization.json.JsonElement): ComicLayout? {
        val obj = el as? JsonObject ?: return null
        val summary = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { itemEl ->
            val o = itemEl as? JsonObject ?: return@mapNotNull null
            val bbox = (o["bbox"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.toDoubleOrNull()?.toInt() }.orEmpty()
            val caption = o["caption"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val prompt = o["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val weight = o["weight"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 1.0
            ComicItem(o["label"]?.jsonPrimitive?.contentOrNull ?: "panel", caption, bbox, o["text"]?.jsonPrimitive?.contentOrNull.orEmpty(), o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(), weight, prompt)
        }
        if (summary.isBlank() && items.isEmpty()) return null
        val rows = obj["rows"]?.jsonPrimitive?.intOrNull ?: 0
        val cols = obj["cols"]?.jsonPrimitive?.intOrNull ?: 0
        return BaiBaiImageParityHelpers.normalizeComicLayout(ComicLayout(summary, items, rows, cols))
    }

    private fun currentFieldMap(e: CharAppearanceEntry): Map<String, String> = linkedMapOf(
        "fandom" to e.fandom, "sex" to e.sex, "hair" to e.hair, "eyes" to e.eyes,
        "skin" to e.skin, "body" to e.body, "extra" to e.extra, "outfit" to e.outfit,
        "raw" to e.raw, "nl" to e.nl,
    )

    private fun applyFieldMap(e: CharAppearanceEntry, map: Map<String, String>): CharAppearanceEntry = e.copy(
        fandom = map["fandom"] ?: e.fandom, sex = map["sex"] ?: e.sex,
        hair = map["hair"] ?: e.hair, eyes = map["eyes"] ?: e.eyes,
        skin = map["skin"] ?: e.skin, body = map["body"] ?: e.body,
        extra = map["extra"] ?: e.extra, outfit = map["outfit"] ?: e.outfit,
        raw = map["raw"] ?: e.raw, nl = map["nl"] ?: e.nl,
    )

    companion object {
        private const val HISTORY_CAP = 50
        private const val DEFAULT_PLANNER_PROMPT = """Return JSON {"images":[{"tag":"danbooru tags","nl":"{{#nl}}scene description{{/nl}}","negative":"","size":"portrait|landscape","characters":[{"name":"","tag":""}]}],"changes":[{"name":"","new":false,"fields":{"hair":"","eyes":"","outfit":""}}]}. Copy [locked] global character appearances verbatim and never modify them."""
        private const val REWRITE_PROMPT = """Rewrite the image prompt into JSON {"images":[{"tag":"danbooru tags","nl":"{{#nl}}scene description{{/nl}}","negative":""}]}. Keep character appearance consistent with the library."""
    }
}
