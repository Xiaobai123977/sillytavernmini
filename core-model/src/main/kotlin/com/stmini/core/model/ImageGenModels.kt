package com.stmini.core.model

import kotlinx.coroutines.flow.StateFlow

/** Native NovelAI and ComfyUI image generation configuration. */
enum class ImageBackendKind { NAI, COMFYUI, WEBUI }
enum class ImageOrientation { PORTRAIT, LANDSCAPE }
enum class ImageRecordStatus { QUEUED, GENERATING, READY, FAILED, CANCELLED }
enum class PreciseReferenceType { CHARACTER, STYLE, CHARACTER_AND_STYLE }
enum class AppearanceSource { MANUAL, AI }
enum class ComfyPresetKind { ILLUSTRATION, COMIC }
enum class ComfyPresetMode { SIMPLE, CUSTOM }

data class ImageGenConfig(
    val backend: ImageBackendKind = ImageBackendKind.NAI,
    val autoPlanOnReply: Boolean = false,
    val autoGenerateImages: Boolean = false,
    val convertToJpg: Boolean = false,
    val maxImagesPerTurn: Int = 2,
    val displaySize: String = "medium",
    val immersiveDisplay: Boolean = false,
    val plannerChannelProviderId: ProviderId? = null,
    val plannerModelId: String? = null,
    val customPlannerPrompt: String? = null,
    val excludedCharacterIds: Set<String> = emptySet(),
    val excludedWorldbookIds: Set<String> = emptySet(),
    val naiEndpoints: List<NaiEndpoint> = listOf(NaiEndpoint("official", "NovelAI", "https://image.novelai.net")),
    val naiPlans: List<NaiPlan> = emptyList(),
    val artistPresets: List<ArtistPreset> = emptyList(),
    val vibes: List<NaiVibeItem> = emptyList(),
    val preciseReferences: List<NaiPreciseRefItem> = emptyList(),
    val comfyServers: List<ComfyServer> = emptyList(),
    val comfyPresets: List<ComfyPreset> = emptyList(),
    val webUi: WebUiConfig = WebUiConfig(),
    val includeMemorySummaryInPrompt: Boolean = true,
)
data class NaiEndpoint(val id:String,val name:String,val baseUrl:String,val secretRef:String?=null,val maxConcurrency:Int=1)
data class NaiVibeRef(val vibeId:String,val strength:Double=0.6)
data class NaiPreciseRefConfig(val referenceId:String,val strength:Double=0.6,val fidelity:Double=0.6)
data class NaiPlan(val id:String,val name:String,val endpointId:String,val model:String="nai-diffusion-4-5-full",val sampler:String="k_euler_ancestral",val noiseSchedule:String="karras",val steps:Int=28,val scale:Double=5.0,val cfgRescale:Double=0.0,val portraitSize:String="832x1216",val landscapeSize:String="1216x832",val orientationLock:Boolean=false,val enableNaturalLanguage:Boolean=false,val artistPresetId:String?=null,val qualityTagsOverride:String?=null,val negativeOverride:String?=null,val activeVibes:List<NaiVibeRef> = emptyList(),val activePreciseRefs:List<NaiPreciseRefConfig> = emptyList())
data class ArtistPreset(val id:String,val name:String,val positiveTags:String="",val qualityTags:String="",val negativeTags:String="",val previewMediaId:String?=null)
data class NaiVibeItem(val id:String,val name:String,val mediaId:String,val encodedByModel:Map<String,String> = emptyMap())
data class NaiPreciseRefItem(val id:String,val name:String,val mediaId:String,val type:PreciseReferenceType=PreciseReferenceType.CHARACTER,val strength:Double=0.6,val fidelity:Double=0.6)
data class ComfyServer(val id:String,val name:String,val baseUrl:String,val maxConcurrency:Int=1)
data class ComfySimpleConfig(val checkpoint:String="",val vae:String="",val clip:String="",val lora:String="",val loraStrength:Double=1.0,val steps:Int=20,val cfg:Double=7.0,val sampler:String="euler",val scheduler:String="normal")
data class ComfyPreset(val id:String,val name:String,val serverId:String,val kind:ComfyPresetKind=ComfyPresetKind.ILLUSTRATION,val mode:ComfyPresetMode=ComfyPresetMode.SIMPLE,val simpleConfig:ComfySimpleConfig=ComfySimpleConfig(),val workflowJson:String="{}",val portraitSize:String="832x1216",val landscapeSize:String="1216x832",val orientationLock:Boolean=false,val enableNaturalLanguage:Boolean=false)
data class WebUiConfig(
    val baseUrl:String = "http://127.0.0.1:7860",
    val checkpoint:String = "",
    val samplerName:String = "Euler a",
    val scheduler:String = "Automatic",
    val steps:Int = 28,
    val cfgScale:Double = 7.0,
    val width:Int = 832,
    val height:Int = 1216,
    val negativePrompt:String = "",
    val enableHr:Boolean = false,
    val hrScale:Double = 1.5,
    val hrUpscaler:String = "Latent",
    val denoisingStrength:Double = 0.7,
    val basicAuthUser:String = "",
    val basicAuthSecretRef:String? = null,
    val orientationLock:Boolean = false,
)
data class ComicItem(val label:String,val caption:String,val bbox:List<Int>,val text:String="",val name:String="",val weight:Double=1.0,val prompt:String="")
data class ComicLayout(val summary:String,val items:List<ComicItem> = emptyList(),val rows:Int=0,val cols:Int=0)
data class CharAppearanceEntry(val id:String,val name:String,val scope:String,val fandom:String="",val sex:String="",val hair:String="",val eyes:String="",val skin:String="",val body:String="",val extra:String="",val outfit:String="",val raw:String="",val nl:String="",val source:AppearanceSource=AppearanceSource.MANUAL,val locked:Boolean=false,val history:List<CharAppearanceChange> = emptyList())
data class CharAppearanceChange(val atEpochMs:Long,val reason:String,val before:Map<String,String>,val after:Map<String,String>)
data class ImageCharacterPrompt(val characterName:String,val tag:String="",val nl:String="")
data class ImageGenMeta(val backend:ImageBackendKind,val model:String="",val artistPresetId:String?=null,val vibeIds:List<String> = emptyList(),val sampler:String="",val steps:Int=0,val scale:Double=0.0,val extras:Map<String,String> = emptyMap())
data class FloorImageRecord(val id:String,val chatId:ChatId,val messageId:MessageId,val swipeIndex:Int=0,val prompt:String,val nl:String="",val negative:String="",val characters:List<ImageCharacterPrompt> = emptyList(),val orientation:ImageOrientation=ImageOrientation.PORTRAIT,val seed:Long=0,val status:ImageRecordStatus=ImageRecordStatus.QUEUED,val mediaId:String?=null,val errorMessage:String?=null,val meta:ImageGenMeta?=null,val createdAtEpochMs:Long=0,val anchorExcerpt:String?=null,val anchorOffset:Int?=null,val missingMedia:Boolean=false,val comicLayout:ComicLayout?=null)
data class ImageGenRequest(val config:ImageGenConfig,val prompt:String,val nl:String="",val negative:String="",val characters:List<ImageCharacterPrompt> = emptyList(),val orientation:ImageOrientation=ImageOrientation.PORTRAIT,val seed:Long=0,val comicLayout:ComicLayout?=null)
data class GeneratedImage(val bytes:ByteArray,val mimeType:String="image/png",val seed:Long?=null)

interface ImageGenClient {
    suspend fun generate(request:ImageGenRequest):DomainResult<GeneratedImage>
    suspend fun encodeVibe(endpoint:NaiEndpoint,model:String,image:ByteArray):DomainResult<String>
    suspend fun comfyObjectInfo(server:ComfyServer):DomainResult<String>
}
interface ImageGenRepository {
    val config:StateFlow<ImageGenConfig>
    val globalAppearances:StateFlow<List<CharAppearanceEntry>>
    val floorImages:StateFlow<Map<ChatId,List<FloorImageRecord>>>
    suspend fun saveConfig(config:ImageGenConfig):DomainResult<Unit>
    suspend fun saveGlobalAppearances(entries:List<CharAppearanceEntry>):DomainResult<Unit>
    suspend fun saveChatAppearances(chatId:ChatId,entries:List<CharAppearanceEntry>):DomainResult<Unit>
    suspend fun chatAppearances(chatId:ChatId):List<CharAppearanceEntry>
    suspend fun saveFloorImages(chatId:ChatId,records:List<FloorImageRecord>):DomainResult<Unit>
    suspend fun deleteChat(chatId:ChatId):DomainResult<Unit>
}
data class MissingImageMediaReport(val chatId:ChatId,val missingRecords:List<FloorImageRecord> = emptyList(),val checkedCount:Int = 0) {
    val missingCount:Int get() = missingRecords.size
    val hasMissing:Boolean get() = missingRecords.isNotEmpty()
}
data class ZhihuijiImportResult(
    val appearances:List<CharAppearanceEntry> = emptyList(),
    val artistPresets:List<ArtistPreset> = emptyList(),
    val positiveTemplates:List<String> = emptyList(),
    val negativeTemplates:List<String> = emptyList(),
    val warnings:List<String> = emptyList(),
) {
    val totalImported:Int get() = appearances.size + artistPresets.size
}

interface ImageGenFacade {
    val config:StateFlow<ImageGenConfig>
    val globalAppearances:StateFlow<List<CharAppearanceEntry>>
    val floorImages:StateFlow<Map<ChatId,List<FloorImageRecord>>>
    suspend fun saveConfig(config:ImageGenConfig):DomainResult<Unit>
    suspend fun plan(chatId:ChatId,messageId:MessageId,reply:String,manual:Boolean=true,swipeIndex:Int=0):DomainResult<List<FloorImageRecord>>
    suspend fun generate(recordId:String):DomainResult<FloorImageRecord>
    suspend fun regenerate(recordId:String):DomainResult<FloorImageRecord>
    suspend fun editAndRegenerate(recordId:String,prompt:String,nl:String=""):DomainResult<FloorImageRecord>
    suspend fun rewritePrompt(recordId:String):DomainResult<FloorImageRecord>
    suspend fun cancel(recordId:String):DomainResult<Unit>
    suspend fun deleteFloorImage(chatId:ChatId,recordId:String):DomainResult<Unit> = DomainResult.Err(DomainError.Validation("unsupported","Floor image deletion is not supported"))
    suspend fun deleteChat(chatId:ChatId):DomainResult<Unit>
    suspend fun rollbackAppearance(chatId:ChatId,entryId:String,historyIndex:Int):DomainResult<CharAppearanceEntry>
    suspend fun planFocusedExcerpt(chatId:ChatId,messageId:MessageId,fullMessageText:String,selectedExcerpt:String,extraHint:String = ""):DomainResult<List<FloorImageRecord>> =
        plan(chatId,messageId,selectedExcerpt.ifBlank { fullMessageText },manual = true)
    suspend fun relocateFloorAnchors(chatId:ChatId,messageId:MessageId,updatedText:String):DomainResult<List<FloorImageRecord>> = DomainResult.Ok(emptyList())
    suspend fun scanMissingMedia(chatId:ChatId):DomainResult<MissingImageMediaReport> = DomainResult.Ok(MissingImageMediaReport(chatId))
    suspend fun saveComicLayout(recordId:String,layout:ComicLayout):DomainResult<Unit> = DomainResult.Ok(Unit)
}
