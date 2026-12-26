package com.stmini.app.di

import android.content.Context
import android.util.Log
import android.webkit.WebView
import com.stmini.app.platform.AppPrefsCodec
import com.stmini.app.platform.DisplayPreferences
import com.stmini.app.platform.ExtensionRuntimeConfig
import com.stmini.app.platform.ImportedFontMeta
import com.stmini.app.platform.PersistentSpeechConfigRepository
import com.stmini.app.platform.AtomicJsonFile
import com.stmini.app.platform.FileModelCatalogCacheStore
import com.stmini.app.platform.AndroidImageTranscoder
import com.stmini.app.platform.AndroidSpeechOutput
import com.stmini.app.platform.SafAssetTransferCoordinator
import com.stmini.core.storage.store.RecoverableBlobStore
import com.stmini.core.storage.store.RecoverableRuntimeStatePersistence
import com.stmini.app.webview.BlobUrlRegistry
import com.stmini.app.webview.DefaultWebViewLocalAssetResolver
import com.stmini.app.webview.HeightReportTracker
import com.stmini.app.webview.NativeFrameSession
import com.stmini.app.webview.WebViewActiveAssetContext
import com.stmini.app.webview.WebViewHostCoordinator
import com.stmini.app.webview.WebViewLocalAssetResolver
import com.stmini.app.webview.StminiWebViewHost
import com.stmini.core.engine.facade.*
import com.stmini.core.engine.memory.MemoryFacadeImpl
import com.stmini.core.engine.memory.MemoryGardener
import com.stmini.core.engine.memory.RecallCoordinator
import com.stmini.core.engine.stscript.StscriptExecutor
import com.stmini.core.engine.stscript.StscriptInjectionPosition
import com.stmini.core.engine.stscript.StscriptPromptInjection
import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.llm.*
import com.stmini.core.model.*
import com.stmini.core.runtime.*
import com.stmini.core.runtime.tavernhelper.*
import com.stmini.core.runtime.xiaobaix.*
import com.stmini.core.runtime.xiaobaix.tasks.*
import com.stmini.core.storage.memory.*
import com.stmini.core.storage.media.JvmMediaAttachmentStore
import com.stmini.core.storage.media.JvmImageSanitizer
import com.stmini.core.storage.media.JvmOfficeDocumentExtractor
import com.stmini.core.storage.repository.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class EmbeddingSelection(val providerId: String = "", val modelId: String = "")

/** Explicit application composition root. */
class StminiAppContainer(
    private val filesDirectory: File,
    modelConfigResolverOverride: ModelConfigResolver? = null,
    llmClientOverride: LlmClient? = null,
    secretStoreOverride: SecretStore? = null,
    blobStoreOverride: RecoverableBlobStore? = null,
    aiConfigRepositoryOverride: AiConfigRepository? = null,
    platformContext: Context? = null,
    speechConfigRepositoryOverride: SpeechConfigRepository? = null,
    private val fontValidator: (File) -> Boolean = { file ->
        runCatching { android.graphics.Typeface.createFromFile(file) != null }.getOrDefault(false)
    },
) {
    private val appContext = platformContext?.applicationContext
    private val fontsCacheDir = File(platformContext?.cacheDir ?: File(filesDirectory, "cache"), "fonts")
    private val clock = SystemClock
    private val ids = UuidIdGenerator
    val blobStore = blobStoreOverride ?: RecoverableBlobStore(File(filesDirectory, "storage"), clock)
    val runtimeStatePersistence: RuntimeStatePersistencePort = RecoverableRuntimeStatePersistence(blobStore)
    val assetTransactionRunner = JvmAssetTransactionRunner()
    val characterRepository: CharacterRepository = JvmCharacterRepository(blobStore, clock, ids, transactionRunner = assetTransactionRunner)
    val worldbookRepository: WorldbookRepository = JvmWorldbookRepository(blobStore, clock, ids, assetTransactionRunner)
    val presetRepository: PresetRepository = JvmPresetRepository(blobStore, clock, ids, assetTransactionRunner)
    val regexRepository: RegexRepository = JvmRegexRepository(blobStore, clock, ids, assetTransactionRunner)
    val quickReplyRepository: QuickReplyRepository = JvmQuickReplyRepository(blobStore, clock, ids, assetTransactionRunner)
    val personaRepository: PersonaRepository = JvmPersonaRepository(blobStore, clock, ids, assetTransactionRunner)
    val groupRepository: GroupRepository = JvmGroupRepository(blobStore, clock, ids, assetTransactionRunner)
    val chatRepository: ChatRepository = JvmChatRepository(blobStore, clock, ids, assetTransactionRunner)
    val settingsRepository: SettingsRepository = JvmSettingsRepository(blobStore, assetTransactionRunner)
    val secretStore: SecretStore = secretStoreOverride ?: InMemorySecretStore()
    val aiConfigRepository: AiConfigRepository = aiConfigRepositoryOverride ?: JvmAiConfigRepository(secretStore)
    val requestLogRepository: RequestLogRepository = JvmRequestLogRepository()
    val catalogScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    val catalogCacheStore: ModelCatalogCacheStore = FileModelCatalogCacheStore(File(filesDirectory, "ai-catalog-v4.json"))
    private val embeddingSelectionFile = AtomicJsonFile(File(filesDirectory, "embedding-selection.json"))
    private val _embeddingSelection = MutableStateFlow(loadEmbeddingSelection())
    val embeddingSelection: StateFlow<EmbeddingSelection> = _embeddingSelection.asStateFlow()
    private val chatGenPrefsFile = AtomicJsonFile(File(filesDirectory, "chat-gen-prefs.json"))
    private val _chatGenPreferences = MutableStateFlow(AppPrefsCodec.decodeChatGen(chatGenPrefsFile.read()))
    val chatGenPreferences: StateFlow<ChatGenPreferences> = _chatGenPreferences.asStateFlow()
    private val displayPrefsFile = AtomicJsonFile(File(filesDirectory, "display-prefs.json"))
    private val _displayPreferences = MutableStateFlow(AppPrefsCodec.decodeDisplay(displayPrefsFile.read()))
    val displayPreferences: StateFlow<DisplayPreferences> = _displayPreferences.asStateFlow()
    private val providerModelsFile = AtomicJsonFile(File(filesDirectory, "provider-models.json"))
    private val _providerModels = MutableStateFlow(AppPrefsCodec.decodeProviderModels(providerModelsFile.read()))
    val providerModels: StateFlow<Map<ProviderId, List<RemoteModelInfo>>> = _providerModels.asStateFlow()
    val modelCatalogRegistry = ModelCatalogRegistry(catalogCacheStore)
    val mediaAttachmentStore: MediaAttachmentStore = JvmMediaAttachmentStore(blobStore)
    val imageSanitizer: ImageSanitizerPort = JvmImageSanitizer(AndroidImageTranscoder())
    val documentExtractor: DocumentExtractorPort = JvmOfficeDocumentExtractor()
    val attachmentIngestService = AttachmentIngestService(imageSanitizer, documentExtractor)
    val modelConfigResolver: ModelConfigResolver = modelConfigResolverOverride ?: ModelConfigResolverImpl(aiConfigRepository, secretStore, clock, modelCatalogRegistry)
    val llmClient: LlmClient = llmClientOverride ?: OkHttpLlmClient(
        aiConfigRepository,
        secretStore,
        mediaAttachmentStore = mediaAttachmentStore,
        modelCatalogRegistry = modelCatalogRegistry,
        requestLogRepository = requestLogRepository,
        recordRequestsProvider = { extensionRuntimeConfig().recordChatRequests },
    )
    val speechConfigRepository: SpeechConfigRepository = speechConfigRepositoryOverride ?: PersistentSpeechConfigRepository(secretStore, AtomicJsonFile(File(filesDirectory, "speech-config.json")))
    val speechClient: SpeechClient = OkHttpSpeechClient(secretStore)
    val speechOutput: SpeechOutputAdapter = platformContext?.let(::AndroidSpeechOutput) ?: NoOpSpeechOutput
    val speechInput: com.stmini.app.platform.AndroidSpeechInput? = platformContext?.let { com.stmini.app.platform.AndroidSpeechInput(it) }
    val speechFacade: SpeechFacade = SpeechFacadeImpl(speechConfigRepository, speechClient, speechOutput)
    init {
        catalogScope.launch { modelCatalogRegistry.restoreFromCache(); modelCatalogRegistry.refresh(force = false) }
    }

    val characterFacade: CharacterFacade = CharacterFacadeImpl(characterRepository, settingsRepository, assetTransactionRunner)
    val resourceFacade: ResourceFacade = ResourceFacadeImpl(worldbookRepository, presetRepository, regexRepository, quickReplyRepository, personaRepository, settingsRepository, assetTransactionRunner)
    val safAssetTransferCoordinator = SafAssetTransferCoordinator(characterFacade, resourceFacade, platformContext)
    val groupFacade: GroupFacade = GroupFacadeImpl(groupRepository)
    val aiGatewayFacade: AiGatewayFacade = AiGatewayFacadeImpl(aiConfigRepository, requestLogRepository, modelConfigResolver, llmClient)
    val memoryStore = JvmMemoryStore(blobStore, assetTransactionRunner, clock)
    val vectorIndex = JvmDerivedVectorIndex(File(filesDirectory, "memory/vectors.json"))
    val embeddingClient: EmbeddingClient = OkHttpEmbeddingClient(aiConfigRepository, secretStore, requestLogRepository, clock = clock)
    val rerankClient: RerankClient = OkHttpRerankClient(secretStore)
    val memoryQueryRewriter: MemoryQueryRewriter = com.stmini.core.engine.memory.HeuristicMemoryQueryRewriter()
    private val _memoryAdvancedConfig = MutableStateFlow(loadMemoryAdvancedSettings())
    val memoryAdvancedConfig: StateFlow<MemoryAdvancedSettings> = _memoryAdvancedConfig.asStateFlow()

    fun updateMemoryAdvancedConfig(settings: MemoryAdvancedSettings) {
        _memoryAdvancedConfig.value = settings
        saveMemoryAdvancedSettings(settings)
    }

    suspend fun saveRerankSecret(apiKey: String): String {
        val ref = "rerank_api_key"
        val trimmed = apiKey.trim()
        if (trimmed.isNotEmpty()) {
            secretStore.put(ref, SecretMaterial.of(trimmed))
        }
        return ref
    }

    private fun loadMemoryAdvancedSettings(): MemoryAdvancedSettings {
        val raw = runCatching { blobStore.read("memory_advanced_config")?.decodeToString() }.getOrNull() ?: return MemoryAdvancedSettings()
        return runCatching {
            val root = Json.parseToJsonElement(raw).jsonObject
            val rerankObj = root["rerank"] as? JsonObject
            val rewriteObj = root["queryRewrite"] as? JsonObject
            val presetName = (rerankObj?.get("preset") as? JsonPrimitive)?.contentOrNull
            val preset = RerankProviderPreset.entries.firstOrNull { it.name == presetName } ?: RerankProviderPreset.OPENAI_COMPATIBLE
            MemoryAdvancedSettings(
                rerankConfig = RerankConfig(
                    enabled = (rerankObj?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: false,
                    preset = preset,
                    baseUrl = (rerankObj?.get("baseUrl") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    model = (rerankObj?.get("model") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    secretRef = (rerankObj?.get("secretRef") as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    topN = ((rerankObj?.get("topN") as? JsonPrimitive)?.intOrNull ?: 12).coerceIn(1, 64),
                    blendWeight = ((rerankObj?.get("blendWeight") as? JsonPrimitive)?.doubleOrNull ?: 0.65).coerceIn(0.0, 1.0),
                    timeoutMs = ((rerankObj?.get("timeoutMs") as? JsonPrimitive)?.longOrNull ?: 15_000L).coerceIn(1_000L, 120_000L),
                ),
                queryRewriteConfig = QueryRewriteConfig(
                    enabled = (rewriteObj?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: false,
                    useLlm = (rewriteObj?.get("useLlm") as? JsonPrimitive)?.booleanOrNull ?: false,
                    maxExpandedTerms = ((rewriteObj?.get("maxExpandedTerms") as? JsonPrimitive)?.intOrNull ?: 8).coerceIn(1, 24),
                ),
                showFloorInlineSummary = (root["showFloorInlineSummary"] as? JsonPrimitive)?.booleanOrNull ?: true,
            )
        }.getOrDefault(MemoryAdvancedSettings())
    }

    private fun saveMemoryAdvancedSettings(settings: MemoryAdvancedSettings) {
        val payload = buildJsonObject {
            put("rerank", buildJsonObject {
                put("enabled", settings.rerankConfig.enabled)
                put("preset", settings.rerankConfig.preset.name)
                put("baseUrl", settings.rerankConfig.baseUrl)
                put("model", settings.rerankConfig.model)
                put("secretRef", settings.rerankConfig.secretRef)
                put("topN", settings.rerankConfig.topN)
                put("blendWeight", settings.rerankConfig.blendWeight)
                put("timeoutMs", settings.rerankConfig.timeoutMs)
            })
            put("queryRewrite", buildJsonObject {
                put("enabled", settings.queryRewriteConfig.enabled)
                put("useLlm", settings.queryRewriteConfig.useLlm)
                put("maxExpandedTerms", settings.queryRewriteConfig.maxExpandedTerms)
            })
            put("showFloorInlineSummary", settings.showFloorInlineSummary)
        }.toString()
        runCatching { blobStore.put("memory_advanced_config", payload.toByteArray(Charsets.UTF_8)) }
    }

    val memoryGardener = MemoryGardener(ids, clock)
    val recallCoordinator = RecallCoordinator(
        memoryStore,
        embeddingClient,
        vectorIndex,
        gardener = memoryGardener,
        identityProvider = ::embeddingIdentity,
        rerankClient = rerankClient,
        queryRewriter = memoryQueryRewriter,
        rerankConfigProvider = { _memoryAdvancedConfig.value.rerankConfig },
        queryRewriteConfigProvider = { _memoryAdvancedConfig.value.queryRewriteConfig },
    )
    val memoryDistiller = AppMemoryDistiller(llmClient, modelConfigResolver, memoryGardener, recallCoordinator, memoryStore, chatRepository, clock, ids)
    val memoryFacade: MemoryFacade = MemoryFacadeImpl(
        memoryStore, recallCoordinator, clock, ids,
        compactor = memoryDistiller::compact,
        distiller = { chatId, through -> memoryDistiller.distill(chatId, through) },
        turnDistiller = { snapshot -> memoryDistiller.distillAutomatically(snapshot) },
        rerankClient = rerankClient,
        queryRewriter = memoryQueryRewriter,
    )
    val chatMemoryAtomicCoordinator: ChatMemoryAtomicCoordinator = JvmChatMemoryAtomicCoordinator(chatRepository, memoryStore, assetTransactionRunner)
    val imageGenClient: ImageGenClient = OkHttpImageGenClient(secretStore, media = mediaAttachmentStore)
    val imageGenRepository: ImageGenRepository = com.stmini.core.storage.image.JvmImageGenRepository(blobStore)
    val imageGenFacade: ImageGenFacade = com.stmini.core.engine.image.ImageGenFacadeImpl(
        imageGenRepository, imageGenClient, modelConfigResolver, llmClient, mediaAttachmentStore, clock, ids,
        transcoder = AndroidImageTranscoder(),
        memorySummaryProvider = { chatId ->
            val atoms = (memoryStore.listAtoms(MemoryScopeKind.CHAT, chatId.value) as? DomainResult.Ok)?.value.orEmpty()
            atoms.sortedByDescending { it.updatedAtEpochMs }.take(6).joinToString("\n") { "- ${it.text.take(180)}" }
        },
    )
    val editorToolboxStore: EditorToolboxStorePort = JvmEditorToolboxStore(blobStore).also { store ->
        com.stmini.app.feature.editors.EditorToolboxHost.inject(store)
    }
    val baiBaiPenService: com.stmini.core.engine.tools.BaiBaiPenService =
        com.stmini.core.engine.tools.BaiBaiPenService(modelConfigResolver, llmClient)
    val worldInfoRecommenderService: com.stmini.core.engine.worldinfo.WorldInfoRecommenderService =
        com.stmini.core.engine.worldinfo.WorldInfoRecommenderService(modelConfigResolver, llmClient)
    val xiaobaiCreativeStore: XiaobaiCreativeStorePort = JvmXiaobaiCreativeStore(blobStore)
    val xiaobaiCreativeService: XiaobaiCreativeSuiteService = XiaobaiCreativeSuiteService(xiaobaiCreativeStore) { clock.nowEpochMs() }.also { svc ->
        com.stmini.app.feature.resources.XiaobaiCreativeHost.install(
            service = svc,
            llmInvoker = { systemPrompt, userPrompt, binding ->
                val resolvedSession = binding.poolEntryId?.takeIf { it.isNotBlank() }?.let { "creative:$it" } ?: "creative"
                when (val planResult = modelConfigResolver.resolvePlan(PlanResolveRequest(sessionKey = resolvedSession))) {
                    is DomainResult.Err -> planResult
                    is DomainResult.Ok -> {
                        val fullSystem = buildString {
                            if (binding.customSystemPrefix.isNotBlank()) {
                                append(binding.customSystemPrefix.trim())
                                append("\n\n")
                            }
                            append(systemPrompt)
                        }
                        val req = LlmRequest.of(
                            sessionKey = resolvedSession,
                            messages = listOf(LlmMessage("system", fullSystem), LlmMessage("user", userPrompt)),
                            samplingOverride = SamplingConfig.of(
                                temperature = binding.temperature.coerceIn(0.0, 2.0),
                                maxOutputTokens = binding.maxOutputTokens.coerceIn(64, 8192),
                            ),
                            stream = false,
                        )
                        val sb = StringBuilder()
                        var err: DomainError? = null
                        llmClient.stream(planResult.value, req).collect { ev ->
                            when (ev) {
                                is LlmStreamEvent.TextDelta -> sb.append(ev.text)
                                is LlmStreamEvent.Failed -> err = ev.error
                                else -> Unit
                            }
                        }
                        val failure = err
                        if (failure != null && sb.isEmpty()) DomainResult.Err(failure)
                        else DomainResult.Ok(sb.toString())
                    }
                }
            },
        )
        com.stmini.app.feature.resources.XiaobaiCreativeHost.contextProvider = { targetChatId ->
            val snap = runCatching { (chatRepository.get(ChatId(targetChatId)) as? DomainResult.Ok)?.value }.getOrNull()
            snap?.messages.orEmpty().map { m ->
                CreativeMessageExcerpt(
                    role = m.speakerName.ifBlank { m.role },
                    content = m.text,
                    hidden = m.isHidden,
                )
            }
        }
        catalogScope.launch { runCatching { svc.restore() } }
    }
    val tagStore: com.stmini.core.model.TagStorePort = com.stmini.core.storage.repository.JvmTagAndDataMaidStore(blobStore)
    val appearanceStore: com.stmini.app.platform.AppearanceAndThemeStore =
        com.stmini.app.platform.AppearanceAndThemeStore(blobStore, clock)
    val expressionSpriteStore: com.stmini.app.platform.ExpressionSpriteStore =
        com.stmini.app.platform.ExpressionSpriteStore(blobStore, clock)
    val bgmAmbientPlayer: com.stmini.app.platform.AndroidBgmAmbientPlayer =
        com.stmini.app.platform.AndroidBgmAmbientPlayer(blobStore, platformContext, clock = clock)
    val connectionProfileService: com.stmini.core.engine.facade.ConnectionProfileService =
        com.stmini.core.engine.facade.ConnectionProfileService(
            store = object : com.stmini.core.model.ConnectionProfileStorePort {
                override suspend fun read(): String? = runCatching { blobStore.read("connection_profiles_state")?.decodeToString() }.getOrNull()
                override suspend fun write(json: String) { runCatching { blobStore.put("connection_profiles_state", json.toByteArray(Charsets.UTF_8)) } }
            },
            clock = { clock.nowEpochMs() },
        ).also { svc ->
            com.stmini.core.engine.facade.ConnectionProfileHost.service = svc
            com.stmini.core.engine.facade.ConnectionProfileHost.currentSetupProvider = {
                val topEntry = aiConfigRepository.poolEntries.value.firstOrNull { it.enabled }
                com.stmini.core.model.ConnectionProfile(
                    id = "snapshot",
                    name = "当前配置",
                    providerId = topEntry?.providerId?.value,
                    poolEntryId = topEntry?.id?.value,
                    modelId = topEntry?.modelId,
                    presetId = settingsRepository.activePresetId.value?.value,
                    temperature = _chatGenPreferences.value.defaultTemperature,
                    maxOutputTokens = _chatGenPreferences.value.defaultMaxResponseTokens,
                    streamEnabled = _chatGenPreferences.value.streamEnabled,
                    updatedAtEpochMs = clock.nowEpochMs(),
                )
            }
            catalogScope.launch { runCatching { svc.restore() } }
        }
    val dataBankStore: com.stmini.core.storage.databank.JvmDataBankStore =
        com.stmini.core.storage.databank.JvmDataBankStore(blobStore, clock)
    val dataBankService: com.stmini.core.engine.databank.DataBankService =
        com.stmini.core.engine.databank.DataBankService(
            store = dataBankStore,
            documentExtractor = com.stmini.core.storage.media.JvmOfficeDocumentExtractor(),
            embeddingClient = embeddingClient,
            embeddingIdentityProvider = ::embeddingIdentity,
            clock = { clock.nowEpochMs() },
        ).also { svc ->
            com.stmini.app.feature.resources.DataBankHost.service = svc
            catalogScope.launch { runCatching { svc.restore() } }
        }
    val translateAndCaptionClient: com.stmini.core.llm.OkHttpTranslateAndCaptionClient =
        com.stmini.core.llm.OkHttpTranslateAndCaptionClient(
            llmDelegate = { systemPrompt, userPrompt ->
                when (val planResult = modelConfigResolver.resolvePlan(PlanResolveRequest(sessionKey = "translate"))) {
                    is DomainResult.Err -> planResult
                    is DomainResult.Ok -> {
                        val req = LlmRequest.of(
                            sessionKey = "translate",
                            messages = listOf(LlmMessage("system", systemPrompt), LlmMessage("user", userPrompt)),
                            samplingOverride = SamplingConfig.of(),
                            stream = false,
                        )
                        val sb = StringBuilder()
                        var err: DomainError? = null
                        llmClient.stream(planResult.value, req).collect { ev ->
                            when (ev) {
                                is LlmStreamEvent.TextDelta -> sb.append(ev.text)
                                is LlmStreamEvent.Failed -> err = ev.error
                                else -> Unit
                            }
                        }
                        val failure = err
                        if (failure != null && sb.isEmpty()) DomainResult.Err(failure)
                        else DomainResult.Ok(sb.toString())
                    }
                }
            },
            visionPoolDelegate = { imageBytes, mimeType, prompt, maxTokens ->
                val resolvedPlan = (modelConfigResolver.resolvePlan(PlanResolveRequest(sessionKey = "caption")) as? DomainResult.Ok)?.value
                val visionTarget = resolvedPlan?.targets?.firstOrNull { it.capabilities.vision }
                if (visionTarget == null) {
                    DomainResult.Err(DomainError.AuthOrConfig("no_vision_model", "模型池中未启用支持视觉的模型"))
                } else {
                    val key = visionTarget.apiKey.unsafeReveal()
                    val started = clock.nowEpochMs()
                    val customCfg = com.stmini.core.model.CaptionConfig(
                        enabled = true,
                        provider = com.stmini.core.model.CaptionProviderKind.OPENAI_COMPATIBLE_VISION,
                        promptTemplate = prompt,
                        customBaseUrl = visionTarget.baseUrl,
                        customModel = visionTarget.modelId,
                        maxTokens = maxTokens,
                    )
                    when (val res = com.stmini.core.llm.OkHttpTranslateAndCaptionClient().captionImage(imageBytes, mimeType, customCfg, key)) {
                        is DomainResult.Err -> res
                        is DomainResult.Ok -> DomainResult.Ok(res.value.copy(elapsedMs = (clock.nowEpochMs() - started).coerceAtLeast(0L)))
                    }
                }
            },
        )
    val translateAndCaptionService: com.stmini.core.engine.facade.TranslateAndCaptionService =
        com.stmini.core.engine.facade.TranslateAndCaptionService(
            translateClient = translateAndCaptionClient,
            captionClient = translateAndCaptionClient,
            stateStore = object : com.stmini.core.model.TranslateStateStore {
                override suspend fun read(): String? = runCatching { blobStore.read("translate_caption_settings")?.decodeToString() }.getOrNull()
                override suspend fun write(json: String) { runCatching { blobStore.put("translate_caption_settings", json.toByteArray(Charsets.UTF_8)) } }
            },
            clock = { clock.nowEpochMs() },
        ).also { svc ->
            com.stmini.app.feature.settings.TranslateAndCaptionHost.service = svc
            catalogScope.launch { runCatching { svc.restore() } }
        }
    val dataMaidScanner: com.stmini.core.model.DataMaidPort = com.stmini.core.storage.repository.JvmDataMaidScanner(
        blobStore = blobStore,
        chatsProvider = {
            chatRepository.sessions.value.mapNotNull { session ->
                runCatching { (chatRepository.get(session.id) as? DomainResult.Ok)?.value }.getOrNull()
            }.flatMap { snapshot -> snapshot.messages.map { message ->
                val attachmentIds = (message.extra.root as? kotlinx.serialization.json.JsonObject)
                    ?.get("stmini_attachments") as? kotlinx.serialization.json.JsonArray
                com.stmini.core.storage.repository.JvmDataMaidScanner.ChatMessageView(
                    attachmentIds.orEmpty().mapNotNull { ref ->
                        ((ref as? kotlinx.serialization.json.JsonObject)?.get("attachmentId") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                    },
                )
            } }
        },
        charactersProvider = { characterRepository.characters.value.map { it.id.value } },
        imagegenMediaIdsProvider = {
            imageGenRepository.floorImages.value.values.flatten().mapNotNull { it.mediaId } +
                imageGenRepository.config.value.artistPresets.mapNotNull { it.previewMediaId } +
                imageGenRepository.config.value.vibes.map { it.mediaId } +
                imageGenRepository.config.value.preciseReferences.map { it.mediaId }
        },
        extraReferencedKeysProvider = {
            _displayPreferences.value.importedFonts.map { font -> "$CUSTOM_FONT_BLOB_PREFIX${font.id}" } +
                appearanceStore.referencedBackgroundKeys() +
                expressionSpriteStore.referencedBlobKeys() +
                bgmAmbientPlayer.referencedBlobKeys()
        },
    )
    val tagAndDataMaidService: com.stmini.core.engine.facade.TagAndDataMaidService =
        com.stmini.core.engine.facade.TagAndDataMaidService(tagStore, dataMaidScanner)
    val completionChimePlayer: com.stmini.app.platform.CompletionChimePlayer = com.stmini.app.platform.CompletionChimePlayer()
    val chatFacade: ChatFacadeImpl = ChatFacadeImpl(characterRepository, worldbookRepository, presetRepository, regexRepository, personaRepository,
        groupRepository, chatRepository, settingsRepository, modelConfigResolver, llmClient, clock, ids,
        memoryHook = memoryFacade as com.stmini.core.engine.memory.ChatMemoryHook,
        chatMemoryCoordinator = chatMemoryAtomicCoordinator,
        mediaAttachmentStore = mediaAttachmentStore,
        imageHook = imageGenFacade as com.stmini.core.engine.image.ChatImageHook,
        preferencesProvider = { _chatGenPreferences.value },
        forceRecommendedWorldbookProvider = { extensionRuntimeConfig().thForceRecommendedWb },
        eventSink = { event -> xiaobaiContextBridge.dispatchEvent(event) },
        swipeDeletionHook = { deletion ->
            tavernVariableService.syncSwipeDeletion(
                chatId = deletion.chatId,
                messageId = deletion.messageId,
                deletedSwipeIndex = deletion.swipeIndex,
                previousSwipeCount = deletion.previousSwipeCount,
            )
            mvuService.onSwipeDeleted(
                chatId = deletion.chatId,
                messageId = deletion.messageId,
                swipeIndex = deletion.swipeIndex,
                previousSwipeCount = deletion.previousSwipeCount,
            )
        },
        scheduledTaskHook = { chatId, eventName, floor ->
            if (extensionRuntimeConfig().xiaobaiEnabled && !com.stmini.core.engine.stscript.StscriptUiBroker.shared.hasInstalledHost()) {
                val active = chatFacade.activeSession.value?.takeIf { it.summary.id == chatId }
                val charId = active?.summary?.characterId?.value
                val presetId = settingsRepository.activePresetId.value?.value
                val msgId = active?.messages?.getOrNull(floor)?.id?.value
                xiaobaiScheduledTasksService.handleEvent(
                    chatId = chatId,
                    event = eventName,
                    floor = floor,
                    characterId = charId,
                    presetId = presetId,
                    messageId = msgId,
                ) { _, commandText ->
                    val scopeKey = ScopeKey.of(VariableScopeKind.CHAT, chatId = chatId)
                    val ctx = ScriptCommandContext.of(
                        commandName = "script",
                        scopeKey = scopeKey,
                    )
                    when (val exec = stscriptExecutor.execute(commandText, ctx)) {
                        is DomainResult.Ok -> DomainResult.Ok(exec.value.output)
                        is DomainResult.Err -> exec
                    }
                }
            }
        },
        imageCaptionHook = { attachmentId, mimeType, modelSupportsVision ->
            val bytes: ByteArray? = when (val loaded = mediaAttachmentStore.get(attachmentId)) {
                is DomainResult.Ok -> loaded.value
                is DomainResult.Err -> null
            }
            if (bytes == null || bytes.isEmpty()) null
            else when (val captioned = translateAndCaptionService.captionImageIfNeeded(bytes, mimeType, modelSupportsVision)) {
                is DomainResult.Ok -> captioned.value
                is DomainResult.Err -> null
            }
        },
        dataBankInjectionHook = { queryText, characterId, chatId ->
            dataBankService.buildPromptInjection(queryText, characterId, chatId)
        },
        creativeInjectionHook = { targetChatId ->
            val preview = xiaobaiCreativeService.injectionPreview(targetChatId)
            if (preview.hasActiveEnaPlan) {
                xiaobaiCreativeService.consumeEnaPlanAfterTurn(targetChatId)
            }
            preview.combinedPrompt.takeIf { it.isNotBlank() }
        })

    val extensionApprovalStore = ExtensionApprovalStoreImpl()
    val scopedVariableRepository = ScopedVariableRepositoryImpl(runtimeStatePersistence)
    val extensionDocumentStore = ExtensionDocumentStoreImpl(runtimeStatePersistence)
    val tavernVariableService = TavernVariableService(
        repository = scopedVariableRepository,
        chats = chatRepository,
        schemaStore = extensionDocumentStore,
        eventSink = { event -> xiaobaiContextBridge.dispatchEvent(event) },
    )
    val tavernChatMessageService = TavernChatMessageService(chatRepository)
    val tavernWorldbookService = TavernWorldbookService(worldbookRepository, settingsRepository)
    val scriptTreeRepository = ScriptTreeRepository(extensionDocumentStore)
    val mvuService = MvuService

    private fun resolveTavernHostMacros(text: String): String {
        val active = chatFacade.activeSession.value
        val charName = active?.summary?.characterId?.let { id -> characterRepository.characters.value.firstOrNull { it.id == id }?.name } ?: ""
        val userName = active?.activePersonaId?.let { id -> personaRepository.personas.value.firstOrNull { it.id == id }?.name } ?: "You"
        var out = text.replace("{{char}}", charName, ignoreCase = true).replace("{{user}}", userName, ignoreCase = true)
        val lastMessage = active?.messages?.lastOrNull()
        if (lastMessage != null) {
            out = out.replace("{{lastMessageId}}", (active.messages.size - 1).toString(), ignoreCase = true)
            out = out.replace("{{lastMessage}}", lastMessage.text, ignoreCase = true)
        }
        return out
    }

    val tavernPromptInjectionSink: TavernPromptInjectionSink = TavernStscriptInjectionSinkAdapter(com.stmini.core.engine.stscript.StscriptPromptInjectionStore.shared)
    val tavernRawImportPort: TavernRawImportPort = TavernRepositoryRawImportPort(characterRepository, worldbookRepository, presetRepository, regexRepository)
    val tavernRuntimeApiService: TavernRuntimeApiService by lazy {
        TavernRuntimeApiService(
            injections = tavernPromptInjectionSink,
            macroResolver = TavernMacroResolver { text, _ -> resolveTavernHostMacros(text) },
            audioHost = TavernAudioHostPort { audioState ->
                val channel = if (audioState.type.equals("ambient", ignoreCase = true)) {
                    com.stmini.core.model.AudioChannelKind.AMBIENT
                } else {
                    com.stmini.core.model.AudioChannelKind.BGM
                }
                val tracks = audioState.playlist.mapIndexed { idx, item ->
                    com.stmini.core.model.AudioTrackItem(
                        id = "th_${channel.name.lowercase()}_$idx",
                        title = item.title.ifBlank { item.url.substringAfterLast('/').ifBlank { "音轨 ${idx + 1}" } },
                        sourceUrl = item.url,
                        channel = channel,
                    )
                }
                if (tracks.isNotEmpty()) {
                    bgmAmbientPlayer.setPlaylist(channel, tracks)
                }
                bgmAmbientPlayer.setVolume(channel, (audioState.settings.volume / 100f).coerceIn(0f, 1f))
                bgmAmbientPlayer.setMuted(channel, audioState.settings.muted)
                val repeatMode = when (audioState.settings.mode.lowercase()) {
                    "single", "one", "loop_one" -> com.stmini.core.model.AudioRepeatMode.LOOP_ONE
                    "random", "shuffle" -> com.stmini.core.model.AudioRepeatMode.SHUFFLE
                    "once", "none" -> com.stmini.core.model.AudioRepeatMode.ONCE
                    else -> com.stmini.core.model.AudioRepeatMode.LOOP_LIST
                }
                bgmAmbientPlayer.setRepeatMode(channel, repeatMode)
                if (audioState.playing && tracks.isNotEmpty()) bgmAmbientPlayer.play(channel)
                else if (!audioState.playing) bgmAmbientPlayer.pause(channel)
            },
            rawImport = tavernRawImportPort,
            lastGenerationIdProvider = { tavernGenerateApiService.lastGenerationId },
        )
    }
    val tavernDataApiService: TavernDataApiService by lazy {
        TavernDataApiService(
            characters = characterRepository,
            presets = presetRepository,
            personas = personaRepository,
            regexes = regexRepository,
            settings = settingsRepository,
            chats = chatRepository,
            worldbooks = worldbookRepository,
            worldbookService = tavernWorldbookService,
            macros = { text -> tavernRuntimeApiService.substitudeMacros(text, null) },
            displayRefresh = { _, _ -> },
        )
    }
    val tavernGeneratePort: TavernGeneratePort by lazy {
        ContainerTavernGeneratePort(
            chatFacade = chatFacade,
            chatRepository = chatRepository,
            characterRepository = characterRepository,
            personaRepository = personaRepository,
            presetRepository = presetRepository,
            settingsRepository = settingsRepository,
            aiConfigRepository = aiConfigRepository,
            secretStore = secretStore,
            modelConfigResolver = modelConfigResolver,
            llmClient = llmClient,
            preferencesProvider = { _chatGenPreferences.value },
            clock = clock,
        )
    }
    val tavernGenerateApiService: TavernGenerateApiService by lazy {
        TavernGenerateApiService(
            port = tavernGeneratePort,
            eventSink = { frameId, scopeEpoch, event, request ->
                val payload = LinkedHashMap<String, String>()
                payload["generation_id"] = request.generationId
                if (event.text.isNotEmpty()) payload["text"] = event.text
                event.callId?.let { payload["call_id"] = it }
                event.name?.let { payload["name"] = it }
                if (event.argumentsDelta.isNotEmpty()) payload["arguments_delta"] = event.argumentsDelta
                event.finishReason?.let { payload["finish_reason"] = it }
                xiaobaiContextBridge.publish(frameId, scopeEpoch, "tavern_generation_" + event.type, payload)
            },
        )
    }
    val tavernHelperRouter: TavernHelperRouter by lazy {
        TavernHelperRouter(
        variables = tavernVariableService,
        messages = tavernChatMessageService,
        worldbook = tavernWorldbookService,
        scripts = scriptTreeRepository,
        mvu = MvuService,
        slashCommandPort = stscriptSlashBridge,
        runtimeApi = tavernRuntimeApiService,
        dataApi = tavernDataApiService,
        generateApi = tavernGenerateApiService,
        generateDelegate = generateDelegate@{ _, request ->
            val session = chatFacade.activeSession.value?.summary?.id
                ?: return@generateDelegate DomainResult.Err(DomainError.Validation("chat_unavailable", "No active chat is available for generation"))
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val text = params["prompt"]?.jsonPrimitive?.contentOrNull
                ?: params["user_input"]?.jsonPrimitive?.contentOrNull
                ?: ""
            chatFacade.sendUserMessage(session, text, "bridge-${request.requestId}").mapDocument { RawJsonDocument.fromJsonObject(buildJsonObject { put("messageId", it.value) }) }
        })
    }
    val xiaobaiStateService = XiaobaiStateService(extensionDocumentStore, scopedVariableRepository)
    val xiaobaiState2Engine = XiaobaiState2Engine(xiaobaiStateService)
    val xiaobaiState3Engine = XiaobaiState3Engine(xiaobaiStateService)
    val xiaobaiScheduledTasksService = XiaobaiScheduledTasksService(extensionDocumentStore)
    val xiaobaiMessageTemplateEngine = XiaobaiMessageTemplateEngine(extensionDocumentStore)
    val xiaobaiVariableUpdater = XiaobaiVariableUpdater(
        generator = { prompt ->
            val updaterSampling = SamplingConfig.of(
                temperature = 0.2,
                maxOutputTokens = 2048,
            )
            val planResult = modelConfigResolver.resolvePlan(
                PlanResolveRequest(
                    sessionKey = "xiaobai-var-updater",
                    globalDefaultSampling = updaterSampling,
                )
            )
            when (planResult) {
                is DomainResult.Err -> throw IllegalStateException(planResult.error.message)
                is DomainResult.Ok -> {
                    val messages = buildList {
                        if (prompt.systemPrompt.isNotBlank()) add(LlmMessage("system", prompt.systemPrompt))
                        add(LlmMessage("user", prompt.userPrompt))
                    }
                    val request = LlmRequest.of(
                        sessionKey = "xiaobai-var-updater",
                        messages = messages,
                        samplingOverride = updaterSampling,
                        stream = false,
                        tools = prompt.tools,
                    )
                    val buffer = StringBuilder()
                    var failureMessage: String? = null
                    llmClient.stream(planResult.value, request).collect { event ->
                        when (event) {
                            is LlmStreamEvent.TextDelta -> buffer.append(event.text)
                            is LlmStreamEvent.StructuredOutputDelta -> buffer.append(event.payload)
                            is LlmStreamEvent.Failed -> failureMessage = event.error.message
                            else -> Unit
                        }
                    }
                    if (failureMessage != null && buffer.isEmpty()) {
                        throw IllegalStateException(failureMessage)
                    }
                    buffer.toString()
                }
            }
        },
        state2Engine = xiaobaiState2Engine,
    )
    val xiaobaiWorldbookBridge = XiaobaiWorldbookBridge(worldbookRepository)
    val xiaobaiVarResolver = XiaobaiVarResolver(scopedVariableRepository)
    private var bridgeForGeneration: WebViewBridgeImpl? = null
    val xiaobaiCallGenerateBridge = XiaobaiCallGenerateBridge({ -1L }, scopeEpochValidator = { epoch -> bridgeForGeneration?.isEpochActive(epoch) == true }, generation = { _, request ->
        val chatId = (request as? JsonObject)?.get("__boundChatId")?.jsonPrimitive?.contentOrNull?.let(::ChatId)
            ?: chatFacade.activeSession.value?.summary?.id ?: throw IllegalStateException("No active chat")
        if (chatFacade.activeSession.value?.summary?.id != chatId) throw IllegalStateException("Bound chat is no longer active")
        val prompt = (request as? JsonObject)?.get("prompt")?.jsonPrimitive?.contentOrNull.orEmpty()
        when (val sent = chatFacade.sendUserMessage(chatId, prompt, "xiaobai-${ids.nextId("request")}")) {
            is DomainResult.Err -> throw IllegalStateException(sent.error.message)
            is DomainResult.Ok -> JsonObject(mapOf("status" to JsonPrimitive("committed"), "messageId" to JsonPrimitive(sent.value.value), "chatId" to JsonPrimitive(chatId.value)))
        }
    })
    val xiaobaiContextBridge = XiaobaiContextBridge { _, _ -> }
    val vareventEngine = VareventEngine()
    val xiaobaiXRouter = XiaobaiXRouter(mapOf(
        "xiaobai.state.get" to { request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val namespace = params["namespace"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: defaultXiaobaiStateNamespace()
            xiaobaiStateService.readNamespace(params["extensionId"]?.jsonPrimitive?.contentOrNull ?: request.extensionId ?: request.runtimeId, namespace, request.scopeEpoch)
                .mapDocument { RawJsonDocument.of(it.value ?: JsonNull) }
        },
        "xiaobai.state.set" to { request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val namespace = params["namespace"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) ?: defaultXiaobaiStateNamespace()
            val write = xiaobaiStateService.writeNamespace(params["extensionId"]?.jsonPrimitive?.contentOrNull ?: request.extensionId ?: request.runtimeId, namespace, request.scopeEpoch,
                request.baseRevision, RawJsonDocument.of(params["value"] ?: JsonNull))
            when (write) {
                is DomainResult.Err -> write
                is DomainResult.Ok -> when (val commit = write.value) {
                    is VariableCommitResult.Committed -> DomainResult.Ok(RawJsonDocument.fromJsonObject(buildJsonObject {
                        put("status", "committed"); put("revision", commit.snapshot.revision)
                    }))
                    is VariableCommitResult.Conflict -> DomainResult.Err(DomainError.Conflict.of(
                        "xiaobai_state", namespace, setOf("revision"), "Xiaobai state revision changed"))
                    is VariableCommitResult.ExpiredEpoch -> DomainResult.Err(DomainError.AuthOrConfig(
                        "expired_epoch", "Xiaobai state scope epoch ${commit.currentEpoch} expired"))
                }
            }
        },
        "xiaobai.worldbook.get" to { request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val id = params["worldbookId"]?.jsonPrimitive?.contentOrNull ?: params["worldbook_id"]?.jsonPrimitive?.contentOrNull
            if (id == null) DomainResult.Err(DomainError.Validation("missing_worldbook_id", "worldbookId is required"))
            else xiaobaiWorldbookBridge.export(WorldbookId(id)).mapDocument(RawJsonDocument::fromJsonString)
        },
        "xiaobai.worldbook.export" to { request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val id = params["worldbookId"]?.jsonPrimitive?.contentOrNull ?: params["worldbook_id"]?.jsonPrimitive?.contentOrNull
            if (id == null) DomainResult.Err(DomainError.Validation("missing_worldbook_id", "worldbookId is required"))
            else xiaobaiWorldbookBridge.export(WorldbookId(id)).mapDocument(RawJsonDocument::fromJsonString)
        },
        "xiaobai.worldbook.import" to worldbookImport@{ request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val raw = params["document"]?.jsonPrimitive?.contentOrNull ?: return@worldbookImport DomainResult.Err(DomainError.Validation("missing_worldbook_document", "document is required"))
            xiaobaiWorldbookBridge.import(raw, params["name"]?.jsonPrimitive?.contentOrNull).mapDocument { detail -> RawJsonDocument.fromJsonObject(buildJsonObject { put("worldbookId", detail.summary.id.value); put("document", detail.rawDocument.root) }) }
        },
        "xiaobai.vars.get" to varsGet@{ request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val path = params["path"]?.jsonPrimitive?.contentOrNull ?: return@varsGet DomainResult.Err(DomainError.Validation("missing_variable_path", "path is required"))
            val scope = ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = params["extensionId"]?.jsonPrimitive?.contentOrNull ?: request.runtimeId)
            xiaobaiVarResolver.resolve(scope, request.scopeEpoch, path).mapDocument { RawJsonDocument.of(it ?: JsonNull) }
        },
        "xiaobai.resolve" to resolveText@{ request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val text = params["text"]?.jsonPrimitive?.contentOrNull ?: return@resolveText DomainResult.Err(DomainError.Validation("missing_resolve_text", "text is required"))
            val scope = ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = params["extensionId"]?.jsonPrimitive?.contentOrNull ?: request.runtimeId)
            xiaobaiVarResolver.replaceMacros(scope, request.scopeEpoch, text).mapDocument { RawJsonDocument.fromJsonObject(buildJsonObject { put("text", it) }) }
        },
        "xiaobai.generate" to { request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val boundChat = bridgeForGeneration?.frameRegistration(request.frameId)?.chatId
            if (boundChat != null && chatFacade.activeSession.value?.summary?.id != boundChat) {
                DomainResult.Err(DomainError.AuthOrConfig("frame_chat_revoked", "The card frame is no longer bound to the active chat"))
            } else {
                val trustedParams = if (boundChat == null) params else JsonObject(params + ("__boundChatId" to JsonPrimitive(boundChat.value)))
                xiaobaiCallGenerateBridge.callGenerate(request.scopeEpoch, trustedParams).mapDocument(RawJsonDocument::of)
            }
        },
        "xiaobai.context.get" to { request -> DomainResult.Ok(RawJsonDocument.fromJsonObject(buildJsonObject { put("frameId", request.frameId); put("scopeEpoch", request.scopeEpoch); put("events", JsonArray(XiaobaiContextBridge.EVENT_NAMES.sorted().map(::JsonPrimitive))) })) },
        "xiaobai.context.ready" to { request ->
            val count = xiaobaiContextBridge.markReady(request.frameId, request.scopeEpoch)
            DomainResult.Ok(RawJsonDocument.fromJsonObject(buildJsonObject { put("drained", count) }))
        },
        "xiaobai.varevent.parse" to { request ->
            val source = (request.params.root as? JsonObject)?.get("source")?.jsonPrimitive?.contentOrNull.orEmpty()
            val parsed = vareventEngine.parse(source)
            DomainResult.Ok(RawJsonDocument.of(JsonArray(parsed.map { JsonPrimitive(it.id) })))
        },
        "xiaobai.varevent.evaluate" to vareventEvaluator@{ request ->
            val params = request.params.root as? JsonObject ?: JsonObject(emptyMap())
            val source = params["source"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val parsed = vareventEngine.parse(source)
            val scope = ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = params["extensionId"]?.jsonPrimitive?.contentOrNull ?: request.runtimeId)
            val values = linkedMapOf<String, JsonElement?>()
            for (path in parsed.flatMap { it.variableTargets }.distinct()) {
                when (val resolved = xiaobaiVarResolver.resolve(scope, request.scopeEpoch, path)) {
                    is DomainResult.Err -> return@vareventEvaluator resolved
                    is DomainResult.Ok -> values[path] = resolved.value
                }
            }
            when (val evaluated = vareventEngine.evaluate(parsed) { path -> values[path] }) {
                is DomainResult.Err -> evaluated
                is DomainResult.Ok -> DomainResult.Ok(RawJsonDocument.of(JsonArray(evaluated.value.map { item -> buildJsonObject {
                    put("id", item.event.id); put("matched", item.matched); item.display?.let { display -> put("display", display) }
                } })))
            }
        },
    ),
        stateService = xiaobaiStateService,
        state2Engine = xiaobaiState2Engine,
        state3Engine = xiaobaiState3Engine,
        variableUpdater = xiaobaiVariableUpdater,
        varResolver = xiaobaiVarResolver,
        vareventEngine = vareventEngine,
    )
    val webViewBridge: WebViewBridgeImpl by lazy {
        WebViewBridgeImpl(extensionApprovalStore, idGenerator = ids, grantedCapabilities = { registration -> registration.requestedCapabilities }, handler = { auth, request ->
        val frameRegistration = bridgeForGeneration?.frameRegistration(auth.frameId)
        val extCfg = extensionRuntimeConfig()
        when {
            frameRegistration?.chatId != null && chatFacade.activeSession.value?.summary?.id != frameRegistration.chatId ->
                DomainResult.Err(DomainError.AuthOrConfig("frame_chat_revoked", "The card frame is no longer bound to the active chat"))
            request.method.startsWith("tavern.mvu.") && (!extCfg.tavernHelperEnabled || !extCfg.mvuEnabled) ->
                DomainResult.Err(DomainError.AuthOrConfig("extension_disabled", "MVU or TavernHelper is disabled"))
            request.method.startsWith("tavern.") && !extCfg.tavernHelperEnabled ->
                DomainResult.Err(DomainError.AuthOrConfig("extension_disabled", "TavernHelper is disabled"))
            (request.method.startsWith("xiaobai.") || request.method.startsWith("xiaobaix.")) && !extCfg.xiaobaiEnabled ->
                DomainResult.Err(DomainError.AuthOrConfig("extension_disabled", "XiaobaiX is disabled"))
            request.method.startsWith("tavern.") -> tavernHelperRouter.route(auth, request)
            else -> {
                val response = xiaobaiXRouter.route(auth, request)
                if (response.status == BridgeResponseStatus.OK) response.payload?.let { DomainResult.Ok(it) }
                    ?: DomainResult.Err(DomainError.IntegrityFailed("empty_bridge_payload", "Bridge returned an empty success payload"))
                else DomainResult.Err(CapabilityUnsupportedError(response.errorCode ?: request.method, response.errorMessage ?: "Bridge capability denied"))
            }
        }
        }, slashCommandPort = deferredStscriptSlashPort).also { bridgeForGeneration = it }
    }
    private val deferredStscriptSlashPort: SlashCommandPort by lazy {
        object : SlashCommandPort {
            override fun classify(script: String) = stscriptSlashBridge.classify(script)
            override suspend fun execute(script: String, chatId: ChatId?, messageId: MessageId?, swipeIndex: Int?, extensionId: String?, scopeEpoch: Long) =
                stscriptSlashBridge.execute(script, chatId, messageId, swipeIndex, extensionId, scopeEpoch)
        }
    }
    val extensionFacade: ExtensionFacade by lazy { ExtensionFacadeImpl(webViewBridge, extensionApprovalStore, runtimeStatePersistence) }
    val appStscriptHostBridge: AppStscriptHostBridge by lazy {
        AppStscriptHostBridge(
            chat = chatFacade,
            characters = characterFacade,
            resources = resourceFacade,
            groups = groupFacade,
            extensions = extensionFacade,
            xiaobaiStateService = xiaobaiStateService,
            xiaobaiVarResolver = xiaobaiVarResolver,
            xiaobaiVariableRepository = scopedVariableRepository,
            xiaobaiState2Engine = xiaobaiState2Engine,
            xiaobaiState3Engine = xiaobaiState3Engine,
            xiaobaiVariableUpdater = xiaobaiVariableUpdater,
            vareventEngine = vareventEngine,
            connectionProfileService = connectionProfileService,
            audioPlayer = bgmAmbientPlayer,
        )
    }
    val stscriptExecutor: StscriptExecutor by lazy { StscriptExecutor(scopedVariableRepository, hostBridge = appStscriptHostBridge) }
    val stscriptSlashBridge: com.stmini.core.engine.stscript.StscriptSlashBridge by lazy { com.stmini.core.engine.stscript.StscriptSlashBridge(stscriptExecutor) }
    val runtimeEpochCoordinator by lazy { RuntimeEpochCoordinator(webViewBridge, scopedVariableRepository, extensionDocumentStore, xiaobaiContextBridge) }
    val webViewHostCoordinator = WebViewHostCoordinator(runtimeEpochCoordinator)
    val webViewLocalAssetResolver: WebViewLocalAssetResolver by lazy {
        DefaultWebViewLocalAssetResolver(
            characterSnapshotProvider = { id -> (characterRepository as? JvmCharacterRepository)?.getContainerSnapshot(id) },
            characterAvatarProvider = { id -> (characterRepository as? JvmCharacterRepository)?.readAvatarBytesSync(id) },
            charactersProvider = { characterRepository.characters.value },
            personasProvider = { personaRepository.personas.value },
            personaDocumentProvider = { id ->
                runCatching {
                    kotlinx.coroutines.runBlocking {
                        (personaRepository.get(id) as? DomainResult.Ok)?.value?.rawDocument
                    }
                }.getOrNull()
            },
            personaAvatarProvider = { id -> runCatching { blobStore.read("persona_avatar:${id.value}") }.getOrNull() },
            mediaBlobProvider = { id -> runCatching { blobStore.read("media_att:$id") }.getOrNull() },
            characterAssetBlobProvider = { charId, relPath ->
                runCatching { blobStore.read("character_asset:${charId.value}:$relPath") }.getOrNull()
            },
            userAvatarBlobProvider = { name -> runCatching { blobStore.read("user_avatar:$name") }.getOrNull() },
            fallbackContextProvider = {
                val active = chatFacade.activeSession.value
                WebViewActiveAssetContext(
                    characterId = active?.summary?.characterId,
                    personaId = active?.activePersonaId,
                )
            },
        )
    }

    private val webViewEpochs = AtomicLong()

    fun createWebViewHost(context: Context, generation: Long = webViewHostCoordinator.hostGeneration.value): StminiWebViewHost = StminiWebViewHost(
        WebView(context), extensionFacade, runtimeEpochCoordinator,
        newSession = { revoke -> createWebViewRuntime(revoke) { message, error -> Log.e("StminiWebViewHost", message, error) } },
        hostCapabilities = emptySet(),
        currentChatId = { chatFacade.activeSession.value?.summary?.id },
        generation = generation,
        onStatus = webViewHostCoordinator::onHostStatus,
        onRendererGone = { callbackGeneration ->
            MainScope().launch { webViewHostCoordinator.requestRebuild("renderer_gone:$callbackGeneration", callbackGeneration) }
        },
        onCardHeightDp = webViewHostCoordinator::onCardHeight,
        localAssetResolver = webViewLocalAssetResolver,
        customCssProvider = { appearanceStore.config.value.customCardCss },
    )

    internal fun createWebViewRuntime(revoke: (String) -> Unit, log: (String, Exception) -> Unit): StminiWebViewHost.HostRuntime {
        val blobs = BlobUrlRegistry(revokeObjectUrl = revoke)
        val heights = HeightReportTracker()
        val session = NativeFrameSession(webViewBridge, webViewEpochs.incrementAndGet(), blobs, heights, log, xiaobaiContextBridge)
        return StminiWebViewHost.HostRuntime(session, blobs, heights)
    }

    fun recoverOnStartup() = blobStore.recoverOnStartup()

    val backupService: com.stmini.core.storage.backup.ZipBackupService = com.stmini.core.storage.backup.ZipBackupService(
        blobStore = blobStore,
        stagingRoot = File(filesDirectory, "backup_staging"),
        configFiles = mapOf(
            "ai-config.json" to File(filesDirectory, "ai-config.json"),
            "speech-config.json" to File(filesDirectory, "speech-config.json"),
            "embedding-selection.json" to File(filesDirectory, "embedding-selection.json"),
            "chat-gen-prefs.json" to File(filesDirectory, "chat-gen-prefs.json"),
            "display-prefs.json" to File(filesDirectory, "display-prefs.json"),
            "provider-models.json" to File(filesDirectory, "provider-models.json"),
        ),
        exportSecrets = { (secretStore as? com.stmini.app.platform.PlainFileSecretStore)?.exportAll().orEmpty() },
        importSecrets = { entries, overwrite -> (secretStore as? com.stmini.app.platform.PlainFileSecretStore)?.importAll(entries, overwrite) },
        onRestored = {
            (characterRepository as? JvmCharacterRepository)?.reloadFromStore()
            (worldbookRepository as? JvmWorldbookRepository)?.reloadFromStore()
            (presetRepository as? JvmPresetRepository)?.reloadFromStore()
            (regexRepository as? JvmRegexRepository)?.reloadFromStore()
            (quickReplyRepository as? JvmQuickReplyRepository)?.reloadFromStore()
            (personaRepository as? JvmPersonaRepository)?.reloadFromStore()
            (groupRepository as? JvmGroupRepository)?.reloadFromStore()
            (chatRepository as? JvmChatRepository)?.reloadFromStore()
            (settingsRepository as? JvmSettingsRepository)?.reloadFromStore()
            memoryStore.reloadFromStore()
            scopedVariableRepository.reloadFromStore()
            extensionDocumentStore.reloadFromStore()
            (extensionFacade as? ExtensionFacadeImpl)?.reloadFromStore()
            (aiConfigRepository as? com.stmini.app.platform.PersistentAiConfigRepository)?.recoverOnStartup()
            (speechConfigRepository as? com.stmini.app.platform.PersistentSpeechConfigRepository)?.recoverOnStartup()
            (imageGenRepository as? com.stmini.core.storage.image.JvmImageGenRepository)?.reloadFromStore()
            (tagStore as? com.stmini.core.storage.repository.JvmTagAndDataMaidStore)?.reloadFromStore()
            appearanceStore.reload()
            expressionSpriteStore.reload()
            bgmAmbientPlayer.reload()
            dataBankStore.reloadFromStore()
            catalogScope.launch {
                runCatching { translateAndCaptionService.restore() }
                runCatching { connectionProfileService.restore() }
                runCatching { dataBankService.restore() }
            }
            _embeddingSelection.value = loadEmbeddingSelection()
            _chatGenPreferences.value = AppPrefsCodec.decodeChatGen(chatGenPrefsFile.read())
            _displayPreferences.value = AppPrefsCodec.decodeDisplay(displayPrefsFile.read())
            _providerModels.value = AppPrefsCodec.decodeProviderModels(providerModelsFile.read())
            runCatching { fontsCacheDir.deleteRecursively() }
            webViewLocalAssetResolver.clearCache()
            chatFacade.activeSession.value?.summary?.id?.let { activeId -> chatFacade.openSession(activeId) }
        },
        clock = clock,
    )

    suspend fun exportBackupToUri(uri: android.net.Uri, options: BackupExportOptions = BackupExportOptions()): DomainResult<BackupReport> {
        val ctx = appContext ?: return DomainResult.Err(DomainError.Validation("context_unavailable", "Android Context is required for SAF backup"))
        return try {
            ctx.contentResolver.openOutputStream(uri, "w")?.use { backupService.export(it, options) }
                ?: DomainResult.Err(DomainError.IntegrityFailed("saf_open_failed", "Could not open backup output stream"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { DomainResult.Err(DomainError.IntegrityFailed("backup_export_failed", failure.message ?: "Backup export failed")) }
    }

    suspend fun restoreBackupFromUri(uri: android.net.Uri, mode: BackupRestoreMode): DomainResult<BackupReport> {
        val ctx = appContext ?: return DomainResult.Err(DomainError.Validation("context_unavailable", "Android Context is required for SAF restore"))
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { backupService.restore(it, mode) }
                ?: DomainResult.Err(DomainError.IntegrityFailed("saf_open_failed", "Could not open backup input stream"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { DomainResult.Err(DomainError.IntegrityFailed("backup_restore_failed", failure.message ?: "Backup restore failed")) }
    }

    fun close() { webViewLocalAssetResolver.clearCache(); catalogScope.cancel(); runCatching { completionChimePlayer.release() }; runCatching { bgmAmbientPlayer.release() }; speechOutput.release(); speechInput?.release() }

    fun saveEmbeddingSelection(providerId: String?, modelId: String?) {
        val next = EmbeddingSelection(providerId?.trim().orEmpty(), modelId?.trim().orEmpty())
        _embeddingSelection.value = next
        runCatching {
            embeddingSelectionFile.write(buildJsonObject {
                put("providerId", JsonPrimitive(next.providerId))
                put("modelId", JsonPrimitive(next.modelId))
            }.toString())
        }
    }

    fun updateChatGenPreferences(next: ChatGenPreferences) {
        _chatGenPreferences.value = next
        runCatching { chatGenPrefsFile.write(AppPrefsCodec.encodeChatGen(next)) }
    }

    fun updateChatGenPreferences(transform: (ChatGenPreferences) -> ChatGenPreferences) {
        updateChatGenPreferences(transform(_chatGenPreferences.value))
    }

    fun updateDisplayPreferences(next: DisplayPreferences) {
        _displayPreferences.value = next
        runCatching { displayPrefsFile.write(AppPrefsCodec.encodeDisplay(next)) }
    }

    fun updateDisplayPreferences(transform: (DisplayPreferences) -> DisplayPreferences) {
        updateDisplayPreferences(transform(_displayPreferences.value))
    }

    fun extensionRuntimeConfig(): ExtensionRuntimeConfig =
        ExtensionRuntimeConfig.fromDocument(extensionFacade.runtimeState.value.settings)

    suspend fun updateExtensionRuntimeConfig(
        transform: (ExtensionRuntimeConfig) -> ExtensionRuntimeConfig,
    ): DomainResult<ExtensionRuntimeSnapshot> {
        (extensionFacade as? ExtensionFacadeImpl)?.recoverSettings()
        val currentDoc = extensionFacade.runtimeState.value.settings
        val current = ExtensionRuntimeConfig.fromDocument(currentDoc)
        val updated = transform(current)
        return extensionFacade.updateSettings(updated.toPatch(currentDoc))
    }

    private fun defaultXiaobaiStateNamespace(): String =
        if (extensionRuntimeConfig().xiaobaiVariablesVersion == "2.0") {
            XiaobaiStateService.STATE2_NAMESPACE
        } else {
            XiaobaiStateService.STATE3_NAMESPACE
        }

    suspend fun fetchAndCacheModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> =
        when (val result = aiGatewayFacade.fetchModels(providerId)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> {
                val updated = _providerModels.value.toMutableMap().apply { put(providerId, result.value) }.toMap()
                _providerModels.value = updated
                withContext(Dispatchers.IO) {
                    runCatching { providerModelsFile.write(AppPrefsCodec.encodeProviderModels(updated)) }
                }
                result
            }
        }

    fun clearProviderModels(providerId: ProviderId) {
        val updated = _providerModels.value.toMutableMap().apply { remove(providerId) }.toMap()
        _providerModels.value = updated
        runCatching { providerModelsFile.write(AppPrefsCodec.encodeProviderModels(updated)) }
    }

    suspend fun importCustomFont(fileName: String, bytes: ByteArray): DomainResult<ImportedFontMeta> = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) {
            return@withContext DomainResult.Err(DomainError.Validation("empty_font", "字体文件为空"))
        }
        if (bytes.size.toLong() > MAX_CUSTOM_FONT_BYTES) {
            return@withContext DomainResult.Err(DomainError.Validation("font_too_large", "字体文件超过 32 MiB 限制"))
        }
        val cleanName = fileName.replace('\\', '/').substringAfterLast('/').trim().ifBlank { "custom-font.ttf" }
        val ext = cleanName.substringAfterLast('.', "").lowercase()
        if (ext != "ttf" && ext != "otf") {
            return@withContext DomainResult.Err(DomainError.Validation("unsupported_font_format", "仅支持 .ttf / .otf 字体文件"))
        }
        val id = ids.nextId("font")
        fontsCacheDir.mkdirs()
        val tempFile = File(fontsCacheDir, "tmp-${UUID.randomUUID()}.$ext")
        try {
            FileOutputStream(tempFile).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!fontValidator(tempFile)) {
                return@withContext DomainResult.Err(DomainError.Validation("invalid_font", "无法解析该字体文件，请确认文件完整有效"))
            }
            blobStore.put("$CUSTOM_FONT_BLOB_PREFIX$id", bytes)
            val cachedFile = File(fontsCacheDir, "$id.$ext")
            moveFileAtomic(tempFile, cachedFile)
            val meta = ImportedFontMeta(
                id = id,
                displayName = cleanName.substringBeforeLast('.').ifBlank { id },
                fileName = cleanName,
                sizeBytes = bytes.size.toLong(),
                addedAtEpochMs = clock.nowEpochMs(),
            )
            updateDisplayPreferences { current -> current.copy(importedFonts = current.importedFonts + meta) }
            DomainResult.Ok(meta)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (failure: Exception) {
            DomainResult.Err(DomainError.IntegrityFailed("font_import_failed", failure.message ?: "导入字体失败"))
        } finally {
            runCatching { Files.deleteIfExists(tempFile.toPath()) }
        }
    }

    suspend fun deleteCustomFont(fontId: String): DomainResult<Unit> = withContext(Dispatchers.IO) {
        try {
            val meta = _displayPreferences.value.importedFonts.firstOrNull { it.id == fontId }
            blobStore.remove("$CUSTOM_FONT_BLOB_PREFIX$fontId")
            meta?.let { m ->
                val ext = m.fileName.substringAfterLast('.', "ttf").lowercase()
                runCatching { Files.deleteIfExists(File(fontsCacheDir, "${m.id}.$ext").toPath()) }
            }
            updateDisplayPreferences { current ->
                current.copy(
                    importedFonts = current.importedFonts.filterNot { it.id == fontId },
                    chatFontId = current.chatFontId?.takeUnless { it == fontId },
                    uiFontId = current.uiFontId?.takeUnless { it == fontId },
                )
            }
            DomainResult.Ok(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Error) {
            throw error
        } catch (failure: Exception) {
            DomainResult.Err(DomainError.IntegrityFailed("font_delete_failed", failure.message ?: "删除字体失败"))
        }
    }

    fun resolveFontFile(fontId: String): File? {
        val meta = _displayPreferences.value.importedFonts.firstOrNull { it.id == fontId } ?: return null
        val ext = meta.fileName.substringAfterLast('.', "ttf").lowercase().takeIf { it == "ttf" || it == "otf" } ?: "ttf"
        val target = File(fontsCacheDir, "${meta.id}.$ext")
        if (target.isFile && target.length() > 0L) return target
        return runCatching {
            val bytes = blobStore.read("$CUSTOM_FONT_BLOB_PREFIX$fontId") ?: return null
            if (bytes.isEmpty() || bytes.size.toLong() > MAX_CUSTOM_FONT_BYTES) return null
            fontsCacheDir.mkdirs()
            val tmp = File(fontsCacheDir, "tmp-${UUID.randomUUID()}.$ext")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                moveFileAtomic(tmp, target)
            } finally {
                runCatching { Files.deleteIfExists(tmp.toPath()) }
            }
            target.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
    }

    private fun moveFileAtomic(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun loadEmbeddingSelection(): EmbeddingSelection = runCatching {
        val raw = embeddingSelectionFile.read() ?: return@runCatching EmbeddingSelection()
        val obj = Json.parseToJsonElement(raw).jsonObject
        EmbeddingSelection(
            providerId = obj["providerId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            modelId = obj["modelId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }.getOrDefault(EmbeddingSelection())

    private fun embeddingIdentity(): EmbeddingModelIdentity? {
        val selected = _embeddingSelection.value
        val provider = if (selected.providerId.isNotBlank() && selected.modelId.isNotBlank()) {
            aiConfigRepository.providers.value.firstOrNull {
                it.id.value == selected.providerId && it.enabled && it.kind != ProviderKind.ANTHROPIC
            }
        } else null
        val activeProvider = provider ?: aiConfigRepository.providers.value.firstOrNull { it.enabled && it.kind != ProviderKind.ANTHROPIC }
            ?: return null
        val model = if (provider != null) {
            selected.modelId
        } else {
            aiConfigRepository.poolEntries.value.firstOrNull { it.enabled && it.providerId == activeProvider.id }?.modelId
                ?: return null
        }
        val dimensions = when {
            activeProvider.kind == ProviderKind.GEMINI -> 768
            model.contains("text-embedding-3-large", ignoreCase = true) -> 3072
            model.contains("text-embedding-3-small", ignoreCase = true) -> 1536
            else -> 1
        }
        return EmbeddingModelIdentity("${activeProvider.id.value}:$model", activeProvider.updatedAtEpochMs.coerceAtLeast(0), dimensions)
    }

    private object NoOpSpeechOutput : SpeechOutputAdapter {
        override suspend fun stop() = Unit
        override suspend fun speakSystem(text: String, voice: String, speed: Double) = Unit
        override suspend fun playAudioBytes(audio: SpeechAudioPayload) = Unit
    }

    private object SystemClock : Clock { override fun nowEpochMs(): Long = System.currentTimeMillis() }
    private object UuidIdGenerator : IdGenerator {
        private val random = java.security.SecureRandom()
        override fun nextId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
        override fun nextToken(bytes: Int): String {
            require(bytes > 0)
            return ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        }
    }

    companion object {
        const val CUSTOM_FONT_BLOB_PREFIX = "custom_font:"
        const val MAX_CUSTOM_FONT_BYTES = 32L * 1024L * 1024L
    }
}

private fun <A, B> DomainResult<A>.mapDocument(transform: (A) -> B): DomainResult<B> = when (this) {
    is DomainResult.Err -> this
    is DomainResult.Ok -> DomainResult.Ok(transform(value))
}


private class TavernStscriptInjectionSinkAdapter(
    private val store: StscriptPromptInjectionStore,
) : TavernPromptInjectionSink {
    private fun toStscript(injection: TavernPromptInjection): StscriptPromptInjection = StscriptPromptInjection(
        id = injection.id,
        value = injection.content,
        position = when (injection.position) {
            "before" -> StscriptInjectionPosition.BEFORE
            "chat" -> StscriptInjectionPosition.IN_CHAT
            "none" -> StscriptInjectionPosition.NONE
            else -> StscriptInjectionPosition.AFTER
        },
        depth = injection.depth,
        role = injection.role,
        scan = injection.shouldScan,
        ephemeral = injection.ephemeral,
    )

    private fun fromStscript(injection: StscriptPromptInjection): TavernPromptInjection = TavernPromptInjection(
        id = injection.id,
        content = injection.value,
        position = when (injection.position) {
            StscriptInjectionPosition.BEFORE -> "before"
            StscriptInjectionPosition.IN_CHAT -> "chat"
            StscriptInjectionPosition.NONE -> "none"
            else -> "after"
        },
        depth = injection.depth,
        role = injection.role,
        shouldScan = injection.scan,
        ephemeral = injection.ephemeral,
    )

    override fun put(chatId: String, injection: TavernPromptInjection): TavernPromptInjection? =
        store.put(chatId, toStscript(injection))?.let(::fromStscript)

    override fun list(chatId: String): List<TavernPromptInjection> = store.list(chatId).map(::fromStscript)

    override fun remove(chatId: String, id: String): Boolean = store.remove(chatId, id)

    override fun flush(chatId: String, id: String?): Int = store.flush(chatId, id)

    override fun removeEphemeral(chatId: String): Int = store.removeEphemeral(chatId).size
}

private class TavernRepositoryRawImportPort(
    private val characters: CharacterRepository,
    private val worldbooks: WorldbookRepository,
    private val presets: PresetRepository,
    private val regexes: RegexRepository,
) : TavernRawImportPort {
    override suspend fun importCharacter(name: String, bytes: ByteArray, fileName: String): DomainResult<JsonElement> =
        when (val result = characters.importBytes(bytes, fileName)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(JsonObject(mapOf(
                "id" to JsonPrimitive(result.value.character.summary.id.value),
                "name" to JsonPrimitive(result.value.character.summary.name),
                "imported" to JsonPrimitive(true),
            )))
        }

    override suspend fun importWorldbook(name: String, content: String): DomainResult<Boolean> =
        when (val result = worldbooks.importJson(content, name)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(true)
        }

    override suspend fun importPreset(name: String, content: String): DomainResult<Boolean> {
        val parsed = runCatching { Json.parseToJsonElement(content) }.getOrNull()
        val body = when (parsed) {
            is JsonObject -> JsonObject(LinkedHashMap(parsed).also { it["name"] = JsonPrimitive(name) }).toString()
            else -> content
        }
        return when (val result = presets.importJson(body, PresetKind.OPENAI)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(true)
        }
    }

    override suspend fun importTavernRegex(name: String, content: String): DomainResult<Boolean> {
        val parsed = runCatching { Json.parseToJsonElement(content) }.getOrNull() as? JsonObject ?: return DomainResult.Ok(false)
        if ("findRegex" !in parsed && "find_regex" !in parsed) return DomainResult.Ok(false)
        val id = parsed["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString().replace("-", "").take(12)
        val newDoc = buildJsonObject {
            parsed.forEach { (key, value) -> put(key, value) }
            put("id", id)
            put("name", name)
            put("scriptName", name)
            if ("disabled" !in parsed) put("disabled", false)
        }
        val created = when (val result = regexes.create(name)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        return when (val patched = replaceFullDocument(created.summary.revision, created.rawDocument.root, newDoc) { patch -> regexes.patch(created.summary.id, patch) }) {
            is DomainResult.Err -> patched
            is DomainResult.Ok -> DomainResult.Ok(true)
        }
    }
}

private fun <T> DomainResult<T>.valueOrNull(): T? = when (this) {
    is DomainResult.Ok -> value
    is DomainResult.Err -> null
}

private suspend fun <T> replaceFullDocument(
    revision: Long,
    currentRoot: JsonElement,
    newRoot: JsonObject,
    apply: suspend (FieldPatch) -> DomainResult<T>,
): DomainResult<T> {
    val oldObj = currentRoot as? JsonObject ?: JsonObject(emptyMap())
    val ops = mutableListOf<FieldPatchOp>()
    val keys = LinkedHashSet<String>().also { it.addAll(oldObj.keys); it.addAll(newRoot.keys) }
    for (key in keys) {
        val old = oldObj[key]
        val new = newRoot[key]
        when {
            new == null && old != null -> ops += FieldPatchOp.of(listOf(key), PatchExpected.Present.of(old), PatchValue.Remove)
            new != null && old == null -> ops += FieldPatchOp.of(listOf(key), PatchExpected.Absent(false), PatchValue.Set.of(new))
            new != null && old != null && !RawJsonDocument.of(new).canonicalEquals(RawJsonDocument.of(old)) ->
                ops += FieldPatchOp.of(listOf(key), PatchExpected.Present.of(old), PatchValue.Set.of(new))
        }
    }
    return apply(FieldPatch.of(revision, ops))
}

private fun JsonObject.hostStr(vararg keys: String): String? {
    for (key in keys) {
        val primitive = this[key] as? JsonPrimitive ?: continue
        if (primitive is JsonNull) return null
        return primitive.contentOrNull ?: primitive.content
    }
    return null
}

private fun JsonObject.hostBool(default: Boolean, vararg keys: String): Boolean =
    keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.booleanOrNull } ?: default

private fun JsonObject.hostDouble(vararg keys: String): Double? =
    keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.doubleOrNull ?: (this[it] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() }

private fun JsonObject.hostInt(vararg keys: String): Int? =
    keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.intOrNull ?: (this[it] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }

private fun JsonObject.hostObj(vararg keys: String): JsonObject? =
    keys.firstNotNullOfOrNull { this[it] as? JsonObject }

private fun JsonObject.hostArr(vararg keys: String): JsonArray? =
    keys.firstNotNullOfOrNull { this[it] as? JsonArray }

private fun normalizeHostRole(raw: String?): String = when (raw?.trim()?.lowercase()) {
    "user" -> "user"
    "assistant" -> "assistant"
    else -> "system"
}

private class ToolCallAccumulator {
    private var id: String? = null
    private var name: String? = null
    private var thoughtSignature: String? = null
    private val arguments = StringBuilder()
    private var seen = false

    fun apply(delta: LlmStreamEvent.ToolCallDelta) {
        seen = true
        if (id.isNullOrBlank() && !delta.id.isNullOrBlank()) id = delta.id
        if (name.isNullOrBlank() && !delta.name.isNullOrBlank()) name = delta.name
        if (delta.argumentsDelta.isNotEmpty()) arguments.append(delta.argumentsDelta)
        if (!delta.thoughtSignature.isNullOrBlank()) thoughtSignature = delta.thoughtSignature
    }

    fun toJson(fallbackId: String): JsonObject? {
        if (!seen) return null
        val toolName = name?.takeIf { it.isNotBlank() } ?: return null
        return buildJsonObject {
            put("id", id?.takeIf { it.isNotBlank() } ?: fallbackId)
            put("type", "function")
            putJsonObject("function") {
                put("name", toolName)
                put("arguments", arguments.toString().ifBlank { "{}" })
            }
            thoughtSignature?.let { put("thought_signature", it) }
        }
    }
}

private class ContainerTavernGeneratePort(
    private val chatFacade: ChatFacade,
    private val chatRepository: ChatRepository,
    private val characterRepository: CharacterRepository,
    private val personaRepository: PersonaRepository,
    private val presetRepository: PresetRepository,
    private val settingsRepository: SettingsRepository,
    private val aiConfigRepository: AiConfigRepository,
    private val secretStore: SecretStore?,
    private val modelConfigResolver: ModelConfigResolver,
    private val llmClient: LlmClient,
    private val preferencesProvider: () -> ChatGenPreferences,
    @Suppress("UNUSED_PARAMETER") private val clock: Clock,
) : TavernGeneratePort {
    override suspend fun generate(request: TavernGenerateRequest, onEvent: suspend (TavernGenerateEvent) -> Unit): DomainResult<JsonElement> {
        val chatId = request.chatId ?: chatFacade.activeSession.value?.summary?.id
        return try {
            runGenerate(request, onEvent, chatId)
        } finally {
            if (chatId != null) StscriptPromptInjectionStore.shared.removeEphemeral(chatId.value)
        }
    }

    private suspend fun resolvePersonaFor(snapshot: ChatSessionSnapshot?): PersonaDetail? {
        snapshot?.activePersonaId?.let { id -> personaRepository.get(id).valueOrNull()?.let { return it } }
        val summary = personaRepository.personas.value.firstOrNull { it.isDefault } ?: personaRepository.personas.value.firstOrNull() ?: return null
        return personaRepository.get(summary.id).valueOrNull()
    }

    private suspend fun presetSampling(presetName: String?): SamplingConfig? {
        val summaries = presetRepository.presets.value
        val activeId = settingsRepository.activePresetId.value
        val summary = presetName?.takeIf { it.isNotBlank() && it != "in_use" }?.let { name ->
            summaries.firstOrNull { it.name.equals(name, true) || it.id.value == name }
        } ?: activeId?.let { id -> summaries.firstOrNull { it.id == id } }
            ?: summaries.firstOrNull { it.isActive }
            ?: return null
        val detail = presetRepository.get(summary.id).valueOrNull() ?: return null
        val obj = detail.rawDocument.root as? JsonObject ?: return null
        val settings = obj.hostObj("settings") ?: return null
        val temperature = settings.hostDouble("temperature")
        val topP = settings.hostDouble("top_p", "topP")
        val topK = settings.hostInt("top_k", "topK")
        val maxTokens = settings.hostInt("max_completion_tokens", "max_tokens", "maxTokens")
        val frequency = settings.hostDouble("frequency_penalty", "frequencyPenalty")
        val presence = settings.hostDouble("presence_penalty", "presencePenalty")
        val effort = settings.hostStr("reasoning_effort", "reasoningEffort")
        if (temperature == null && topP == null && topK == null && maxTokens == null && frequency == null && presence == null && effort == null) return null
        return SamplingConfig.of(
            temperature = temperature, topP = topP, topK = topK, maxOutputTokens = maxTokens,
            presencePenalty = presence, frequencyPenalty = frequency, reasoningEffort = effort,
        )
    }

    private fun mergeSampling(base: SamplingConfig, override: SamplingConfig?): SamplingConfig {
        if (override == null) return base
        val stops = if (override.stopSequences is OptionalField.Explicit) override.stopSequences else base.stopSequences
        return SamplingConfig.of(
            temperature = override.temperature ?: base.temperature,
            topP = override.topP ?: base.topP,
            topK = override.topK ?: base.topK,
            maxOutputTokens = override.maxOutputTokens ?: base.maxOutputTokens,
            presencePenalty = override.presencePenalty ?: base.presencePenalty,
            frequencyPenalty = override.frequencyPenalty ?: base.frequencyPenalty,
            stopSequences = stops,
            reasoningEffort = override.reasoningEffort ?: base.reasoningEffort,
            toolCallingEnabled = base.toolCallingEnabled,
        )
    }

    private fun customSampling(custom: TavernCustomApiConfig): SamplingConfig = SamplingConfig.of(
        temperature = custom.temperature,
        topP = custom.topP,
        topK = custom.topK,
        maxOutputTokens = custom.maxTokens,
        presencePenalty = custom.presencePenalty,
        frequencyPenalty = custom.frequencyPenalty,
    )

    private suspend fun buildCustomPlan(custom: TavernCustomApiConfig, sampling: SamplingConfig): DomainResult<GenerationPlan> {
        val kind = when {
            custom.source?.contains("anthropic", true) == true || custom.source?.contains("claude", true) == true -> ProviderKind.ANTHROPIC
            custom.source?.contains("gemini", true) == true || custom.source?.contains("google", true) == true -> ProviderKind.GEMINI
            else -> ProviderKind.OPENAI_COMPATIBLE
        }
        var baseUrl = custom.apiUrl?.trim()
        var model = custom.model?.trim()
        var headers: Map<String, String> = emptyMap()
        var apiKey: SecretMaterial? = custom.key?.let(SecretMaterial::of)
        var wireMode: OpenAiWireMode? = if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null
        custom.proxyPreset?.let { proxy ->
            val provider = aiConfigRepository.providers.value.firstOrNull { it.name.equals(proxy, true) || it.id.value == proxy }
            val pool = aiConfigRepository.poolEntries.value.firstOrNull {
                it.displayName.equals(proxy, true) || it.id.value == proxy || (provider != null && it.providerId == provider.id)
            }
            val resolvedProvider = provider ?: pool?.providerId?.let { pid -> aiConfigRepository.providers.value.firstOrNull { it.id == pid } }
            if (resolvedProvider != null) {
                if (baseUrl.isNullOrBlank()) baseUrl = resolvedProvider.baseUrl
                if (model.isNullOrBlank()) model = pool?.modelId
                headers = resolvedProvider.defaultHeaders
                wireMode = resolvedProvider.apiWireMode ?: if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null
                if (apiKey == null && secretStore != null) apiKey = secretStore.get(pool?.overrideSecretRef ?: resolvedProvider.secretRef)
            }
        }
        if (baseUrl.isNullOrBlank()) return DomainResult.Err(DomainError.Validation("missing_custom_api_url", "custom_api.apiurl or proxy_preset is required"))
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            return DomainResult.Err(DomainError.Validation("invalid_custom_api_url", "custom_api.apiurl must be an http(s) URL"))
        }
        val target = ResolvedExecutionTarget.of(
            poolEntryId = PoolEntryId("custom-api"),
            providerId = ProviderId("custom-api"),
            providerKind = kind,
            baseUrl = baseUrl,
            apiWireMode = wireMode,
            modelId = model?.takeIf { it.isNotBlank() } ?: "gpt-4o",
            headers = headers,
            additionalSensitiveHeaderNames = emptySet(),
            apiKey = apiKey ?: SecretMaterial.of(""),
            sampling = sampling,
            capabilities = ResolvedModelCapabilities(vision = true, pdf = false),
        )
        return DomainResult.Ok(GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig()))
    }

    private fun imageAttachments(images: List<TavernGenerateImage>): List<LlmAttachmentPart> =
        images.map { LlmAttachmentPart.ofInline(AttachmentKind.IMAGE, it.mimeType, it.fileName, it.base64, "[image]") }

    private fun buildUserMessage(text: String?, images: List<TavernGenerateImage>, interp: (String) -> String): LlmMessage? {
        val content = interp(text ?: "")
        if (content.isBlank() && images.isEmpty()) return null
        return LlmMessage("user", content, attachments = imageAttachments(images))
    }

    private suspend fun runGenerate(request: TavernGenerateRequest, onEvent: suspend (TavernGenerateEvent) -> Unit, chatId: ChatId?): DomainResult<JsonElement> {
        val snapshot = when (val loaded = chatId?.let { chatRepository.get(it) }) {
            is DomainResult.Err -> if (request.mode == TavernGenerateMode.GENERATE) return loaded else null
            is DomainResult.Ok -> loaded.value
            null -> if (request.mode == TavernGenerateMode.GENERATE) {
                return DomainResult.Err(DomainError.Validation("chat_unavailable", "No chat is available for generation"))
            } else null
        }
        val character = snapshot?.summary?.characterId?.let { characterRepository.get(it).valueOrNull() }
        val persona = resolvePersonaFor(snapshot)
        val characterName = character?.summary?.name.orEmpty()
        val userName = persona?.summary?.name?.takeIf { it.isNotBlank() } ?: "You"
        fun interp(text: String): String = text.replace("{{char}}", characterName, ignoreCase = true).replace("{{user}}", userName, ignoreCase = true)
        val overrides = request.overrides
        val rawCharacterData = (character?.rawDocument?.root as? JsonObject)?.let { root -> root.hostObj("data") ?: root }
        val charDescription = overrides?.hostStr("char_description") ?: character?.description.orEmpty()
        val charPersonality = overrides?.hostStr("char_personality") ?: character?.personality.orEmpty()
        val scenario = overrides?.hostStr("scenario") ?: character?.scenario.orEmpty()
        val personaDescription = overrides?.hostStr("persona_description") ?: persona?.description.orEmpty()
        val dialogueExamples = overrides?.hostStr("dialogue_examples") ?: rawCharacterData?.hostStr("mes_example").orEmpty()
        val chatHistoryOverride = overrides?.hostObj("chat_history", "chatHistory")
        val authorNote = chatHistoryOverride?.hostStr("author_note") ?: overrides?.hostStr("author_note")

        fun historyMessages(): List<LlmMessage> {
            val max = request.maxChatHistory
            val overridePrompts = chatHistoryOverride?.hostArr("prompts")
            if (overridePrompts != null) {
                val mapped = overridePrompts.mapNotNull { element ->
                    val obj = element as? JsonObject ?: return@mapNotNull null
                    val role = normalizeHostRole(obj.hostStr("role"))
                    val content = interp(obj.hostStr("content") ?: "")
                    if (content.isBlank()) null else LlmMessage(role, content)
                }
                return if (max != null) mapped.takeLast(max.coerceAtLeast(0)) else mapped
            }
            val source = snapshot?.messages.orEmpty().filterNot { it.isHidden }
            val limited = if (max != null) source.takeLast(max.coerceAtLeast(0)) else source
            return limited.map { message ->
                val role = if (message.isSystem) "system" else if (message.role.equals("user", true)) "user" else "assistant"
                LlmMessage(role, interp(message.text))
            }
        }

        val messages = mutableListOf<LlmMessage>()
        if (request.mode == TavernGenerateMode.GENERATE_RAW) {
            val history = historyMessages()
            val userMessage = buildUserMessage(request.userInput, request.images, ::interp)
            fun expandPlaceholder(placeholder: String): List<LlmMessage> = when (placeholder) {
                "world_info_before" -> overrides?.hostStr("world_info_before")?.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", interp(it))) } ?: emptyList()
                "world_info_after" -> overrides?.hostStr("world_info_after")?.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", interp(it))) } ?: emptyList()
                "persona_description" -> personaDescription.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", interp(it))) } ?: emptyList()
                "char_description" -> charDescription.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", "{{char}}'s description:\n" + it)) } ?: emptyList()
                "char_personality" -> charPersonality.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", "{{char}}'s personality:\n" + it)) } ?: emptyList()
                "scenario" -> scenario.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", "Scenario: " + it)) } ?: emptyList()
                "dialogue_examples" -> dialogueExamples.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", interp(it))) } ?: emptyList()
                "chat_history" -> history
                "user_input" -> userMessage?.let { listOf(it) } ?: emptyList()
                else -> overrides?.hostStr(placeholder)?.takeIf { it.isNotBlank() }?.let { listOf(LlmMessage("system", interp(it))) } ?: emptyList()
            }
            var userInputUsed = false
            if (request.orderedPrompts.isNotEmpty()) {
                request.systemPrompt?.takeIf { it.isNotBlank() }?.let { messages += LlmMessage("system", interp(it)) }
                for (prompt in request.orderedPrompts) {
                    val placeholder = prompt.placeholder?.trim()?.lowercase()
                    if (!placeholder.isNullOrBlank()) {
                        if (placeholder == "user_input") {
                            userInputUsed = true
                            val content = prompt.content ?: request.userInput
                            val combinedImages = if (prompt.images.isNotEmpty()) prompt.images else request.images
                            buildUserMessage(content, combinedImages, ::interp)?.let { messages += it }
                        } else {
                            messages += expandPlaceholder(placeholder)
                        }
                    } else {
                        val role = normalizeHostRole(prompt.role)
                        val content = interp(prompt.content ?: "")
                        if (content.isNotBlank() || prompt.images.isNotEmpty()) {
                            messages += LlmMessage(role, content, attachments = imageAttachments(prompt.images))
                        }
                    }
                }
                if (!userInputUsed) userMessage?.let { messages += it }
            } else {
                request.systemPrompt?.takeIf { it.isNotBlank() }?.let { messages += LlmMessage("system", interp(it)) }
                for (placeholder in listOf("char_description", "char_personality", "scenario", "persona_description", "chat_history", "user_input")) {
                    if (placeholder == "user_input") {
                        userInputUsed = true
                        userMessage?.let { messages += it }
                    } else {
                        messages += expandPlaceholder(placeholder)
                    }
                }
                if (!userInputUsed) userMessage?.let { messages += it }
            }
        } else {
            val systemParts = mutableListOf<String>()
            request.systemPrompt?.takeIf { it.isNotBlank() }?.let { systemParts.add(it) }
            character?.systemPrompt?.takeIf { it.isNotBlank() }?.let { systemParts.add(it) }
            overrides?.hostStr("world_info_before")?.takeIf { it.isNotBlank() }?.let { systemParts.add(it) }
            charDescription.takeIf { it.isNotBlank() }?.let { systemParts.add("{{char}}'s description:\n" + it) }
            charPersonality.takeIf { it.isNotBlank() }?.let { systemParts.add("{{char}}'s personality:\n" + it) }
            scenario.takeIf { it.isNotBlank() }?.let { systemParts.add("Scenario: " + it) }
            personaDescription.takeIf { it.isNotBlank() }?.let { systemParts.add("User persona:\n" + it) }
            overrides?.hostStr("world_info_after")?.takeIf { it.isNotBlank() }?.let { systemParts.add(it) }
            if (systemParts.isNotEmpty()) messages += LlmMessage("system", interp(systemParts.joinToString("\n\n")))
            messages += historyMessages()

            val injections = mutableListOf<TavernPromptInjection>()
            injections += request.injects
            if (chatId != null) {
                injections += StscriptPromptInjectionStore.shared.list(chatId.value).map { stored ->
                    TavernPromptInjection(
                        id = stored.id,
                        content = stored.value,
                        position = when (stored.position) {
                            StscriptInjectionPosition.BEFORE -> "before"
                            StscriptInjectionPosition.IN_CHAT -> "chat"
                            StscriptInjectionPosition.NONE -> "none"
                            else -> "after"
                        },
                        depth = stored.depth,
                        role = stored.role,
                        shouldScan = stored.scan,
                        ephemeral = stored.ephemeral,
                    )
                }
            }
            for (injection in injections) {
                val position = TavernPromptInjection.normalizePosition(injection.position)
                if (position == "none") continue
                val message = LlmMessage(TavernPromptInjection.normalizeRole(injection.role), interp(injection.content))
                when (position) {
                    "before" -> messages.add(0, message)
                    "after" -> {
                        val index = if (messages.isNotEmpty() && messages.first().role == "system") 1 else 0
                        messages.add(index.coerceIn(0, messages.size), message)
                    }
                    else -> {
                        val depth = injection.depth.coerceAtLeast(0)
                        messages.add((messages.size - depth).coerceIn(0, messages.size), message)
                    }
                }
            }
            authorNote?.takeIf { it.isNotBlank() }?.let { note ->
                val index = (messages.size - 4).coerceIn(0, messages.size)
                messages.add(index, LlmMessage("system", interp(note)))
            }
            buildUserMessage(request.userInput, request.images, ::interp)?.let { messages += it }
        }
        if (messages.isEmpty()) return DomainResult.Err(DomainError.Validation("empty_prompt", "Generation requires at least one prompt message"))

        val prefs = preferencesProvider()
        val globalSampling = SamplingConfig.of(
            temperature = prefs.defaultTemperature,
            topP = prefs.defaultTopP,
            topK = prefs.defaultTopK,
            maxOutputTokens = prefs.defaultMaxResponseTokens,
            presencePenalty = prefs.defaultPresencePenalty,
            frequencyPenalty = prefs.defaultFrequencyPenalty,
        )
        val presetSampling = presetSampling(request.presetName)
        var sampling = mergeSampling(globalSampling, presetSampling)
        request.customApi?.let { custom -> sampling = mergeSampling(sampling, customSampling(custom)) }

        val plan = when (val custom = request.customApi) {
            null -> when (val resolved = modelConfigResolver.resolvePlan(PlanResolveRequest(
                sessionKey = chatId?.value,
                presetSamplingOverride = presetSampling,
                globalDefaultSampling = globalSampling,
            ))) {
                is DomainResult.Err -> return resolved
                is DomainResult.Ok -> {
                    val value = resolved.value
                    if (value.status != PlanStatus.READY || value.targets.isEmpty()) {
                        DomainResult.Err(DomainError.AuthOrConfig(value.status.name.lowercase(), value.diagnosticMessage ?: "No AI configuration is ready for generation"))
                    } else DomainResult.Ok(value)
                }
            }
            else -> buildCustomPlan(custom, sampling)
        }
        val resolvedPlan = when (plan) {
            is DomainResult.Err -> return plan
            is DomainResult.Ok -> plan.value
        }

        val toolDefinitions = request.tools.map { tool -> LlmToolDefinition(tool.name, tool.description, tool.parameters) }
        val toolChoiceMode = when (request.toolChoice?.mode) {
            "auto" -> ToolChoiceMode.AUTO
            "none" -> ToolChoiceMode.NONE
            "required" -> ToolChoiceMode.REQUIRED
            "named" -> ToolChoiceMode.NAMED
            else -> null
        }
        val llmRequest = LlmRequest.of(
            sessionKey = chatId?.value,
            messages = messages,
            samplingOverride = sampling,
            stream = request.shouldStream,
            tools = toolDefinitions,
            toolChoiceMode = toolChoiceMode,
            toolChoiceName = request.toolChoice?.name,
            reasoningEffort = sampling.reasoningEffort,
        )

        val text = StringBuilder()
        val thinking = StringBuilder()
        val toolAccumulators = LinkedHashMap<Int, ToolCallAccumulator>()
        var failure: DomainError? = null
        try {
            llmClient.stream(resolvedPlan, llmRequest).collect { event ->
                when (event) {
                    is LlmStreamEvent.TextDelta -> {
                        text.append(event.text)
                        if (request.shouldStream) onEvent(TavernGenerateEvent("delta", text = event.text))
                    }
                    is LlmStreamEvent.ThinkingDelta -> {
                        thinking.append(event.text)
                        if (request.shouldStream) onEvent(TavernGenerateEvent("thinking", text = event.text))
                    }
                    is LlmStreamEvent.ToolCallDelta -> {
                        toolAccumulators.getOrPut(event.index) { ToolCallAccumulator() }.apply(event)
                        if (request.shouldStream) {
                            onEvent(TavernGenerateEvent("tool_call", callId = event.id, name = event.name, argumentsDelta = event.argumentsDelta))
                        }
                    }
                    is LlmStreamEvent.StructuredOutputDelta -> {
                        text.append(event.payload)
                        if (request.shouldStream) onEvent(TavernGenerateEvent("structured_output", text = event.payload))
                    }
                    is LlmStreamEvent.Completed -> {
                        if (request.shouldStream) onEvent(TavernGenerateEvent("completed", finishReason = event.finishReason))
                    }
                    is LlmStreamEvent.Failed -> failure = event.error
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return DomainResult.Err(DomainError.LlmFailure(LlmErrorCode.PROVIDER_ERROR, retryable = false, allowCredentialFailover = false, message = error.message ?: "Generation failed"))
        }
        failure?.let { return DomainResult.Err(it) }

        val toolCalls = toolAccumulators.entries.sortedBy { it.key }.mapNotNull { (index, accumulator) -> accumulator.toJson("call_" + index) }
        val content = text.toString()
        if (!request.shouldReturnReasoning && toolCalls.isEmpty()) return DomainResult.Ok(JsonPrimitive(content))
        return DomainResult.Ok(buildJsonObject {
            put("content", content)
            if (request.shouldReturnReasoning && thinking.isNotEmpty()) put("reasoning", thinking.toString())
            if (toolCalls.isNotEmpty()) put("tool_calls", JsonArray(toolCalls))
        })
    }

    override suspend fun stop(generationId: String): Boolean = true

    override suspend fun stopAll(): Int = 0

    override suspend fun getModelList(customApi: TavernCustomApiConfig?): DomainResult<List<String>> {
        if (customApi?.apiUrl != null) return DomainResult.Ok(listOfNotNull(customApi.model))
        return DomainResult.Ok(aiConfigRepository.poolEntries.value.filter { it.enabled }.map { it.modelId }.distinct())
    }
}

data class MemoryAdvancedSettings(
    val rerankConfig: RerankConfig = RerankConfig(),
    val queryRewriteConfig: QueryRewriteConfig = QueryRewriteConfig(),
    val showFloorInlineSummary: Boolean = true,
)
