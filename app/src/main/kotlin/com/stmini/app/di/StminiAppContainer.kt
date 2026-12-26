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
import com.stmini.core.llm.*
import com.stmini.core.model.*
import com.stmini.core.runtime.*
import com.stmini.core.runtime.tavernhelper.*
import com.stmini.core.runtime.xiaobaix.*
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
    val memoryGardener = MemoryGardener(ids, clock)
    val recallCoordinator = RecallCoordinator(memoryStore, embeddingClient, vectorIndex, gardener = memoryGardener, identityProvider = ::embeddingIdentity)
    val memoryDistiller = AppMemoryDistiller(llmClient, modelConfigResolver, memoryGardener, recallCoordinator, memoryStore, chatRepository, clock, ids)
    val memoryFacade: MemoryFacade = MemoryFacadeImpl(memoryStore, recallCoordinator, clock, ids,
        compactor = memoryDistiller::compact,
        distiller = { chatId, through -> memoryDistiller.distill(chatId, through) },
        turnDistiller = { snapshot -> memoryDistiller.distillAutomatically(snapshot) })
    val chatMemoryAtomicCoordinator: ChatMemoryAtomicCoordinator = JvmChatMemoryAtomicCoordinator(chatRepository, memoryStore, assetTransactionRunner)
    val imageGenClient: ImageGenClient = OkHttpImageGenClient(secretStore, media = mediaAttachmentStore)
    val imageGenRepository: ImageGenRepository = com.stmini.core.storage.image.JvmImageGenRepository(blobStore)
    val imageGenFacade: ImageGenFacade = com.stmini.core.engine.image.ImageGenFacadeImpl(
        imageGenRepository, imageGenClient, modelConfigResolver, llmClient, mediaAttachmentStore, clock, ids,
        transcoder = AndroidImageTranscoder(),
    )
    val chatFacade: ChatFacade = ChatFacadeImpl(characterRepository, worldbookRepository, presetRepository, regexRepository, personaRepository,
        groupRepository, chatRepository, settingsRepository, modelConfigResolver, llmClient, clock, ids,
        memoryHook = memoryFacade as com.stmini.core.engine.memory.ChatMemoryHook,
        chatMemoryCoordinator = chatMemoryAtomicCoordinator,
        mediaAttachmentStore = mediaAttachmentStore,
        imageHook = imageGenFacade as com.stmini.core.engine.image.ChatImageHook,
        preferencesProvider = { _chatGenPreferences.value },
        forceRecommendedWorldbookProvider = { extensionRuntimeConfig().thForceRecommendedWb })

    val extensionApprovalStore = ExtensionApprovalStoreImpl()
    val scopedVariableRepository = ScopedVariableRepositoryImpl(runtimeStatePersistence)
    val extensionDocumentStore = ExtensionDocumentStoreImpl(runtimeStatePersistence)
    val tavernVariableService = TavernVariableService(scopedVariableRepository, chatRepository)
    val tavernChatMessageService = TavernChatMessageService(chatRepository)
    val tavernWorldbookService = TavernWorldbookService(worldbookRepository, settingsRepository)
    val scriptTreeRepository = ScriptTreeRepository(extensionDocumentStore)
    val mvuService = MvuService
    val tavernHelperRouter: TavernHelperRouter by lazy {
        TavernHelperRouter(
        variables = tavernVariableService,
        messages = tavernChatMessageService,
        worldbook = tavernWorldbookService,
        scripts = scriptTreeRepository,
        mvu = MvuService,
        slashCommandPort = stscriptSlashBridge,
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
    ))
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
    val appStscriptHostBridge: AppStscriptHostBridge by lazy { AppStscriptHostBridge(chatFacade, characterFacade, resourceFacade, groupFacade, extensionFacade) }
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

    fun close() { webViewLocalAssetResolver.clearCache(); catalogScope.cancel(); speechOutput.release() }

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
