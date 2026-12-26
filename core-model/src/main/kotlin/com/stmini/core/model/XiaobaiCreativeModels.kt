package com.stmini.core.model

/**
 * Batch 11 · P3-05 小白X 剧情创作套件共享模型。
 * 纯 Kotlin，无 Android / java.io.File / java.nio.file 依赖；仅依赖 kotlinx.serialization.json 的调用方编解码。
 *
 * 组成：
 *  - 共享副文本 API 预设绑定（复用既有 ConnectionProfile / AiPoolEntry，绝不新建 API Key 孤岛）
 *  - 小白板剧情大纲（StoryOutlineDocument / StoryOutlineAct）
 *  - Ena 剧情规划器（EnaPlannerConfig / EnaPlanSnapshot）
 *  - 上下文过滤输入摘要与注入预览（CreativeMessageExcerpt / CreativeInjectionPreview）
 *  - 持久化端口 XiaobaiCreativeStorePort（单键 RecoverableBlobStore 实现，自动进入 ZipBackupService 备份）
 */

/** 副文本 API 用途：不同用途可覆盖默认绑定。 */
enum class SecondaryTextApiPurpose(val labelZh: String) {
    STORY_OUTLINE("小白板大纲"),
    ENA_PLANNER("Ena 规划"),
    WORLD_INFO_RECOMMENDER("世界书推荐"),
    GENERAL_UTILITY("通用工具"),
}

/**
 * 副文本 API 绑定：仅保存对既有 ConnectionProfile / AiPoolEntry 的引用，
 * 不持有任何 API Key 明文（密钥仍由 SecretStore 统一管理）。
 */
data class SecondaryTextApiBinding(
    val connectionProfileId: String? = null,
    val poolEntryId: String? = null,
    val temperature: Double = 0.7,
    val maxOutputTokens: Int = 1200,
    val customSystemPrefix: String = "",
) {
    val hasTarget: Boolean get() = !connectionProfileId.isNullOrBlank() || !poolEntryId.isNullOrBlank()
}

/** 副文本 API 预设集合：默认绑定 + 按用途覆盖。 */
data class SecondaryTextApiPresets(
    val defaultBinding: SecondaryTextApiBinding = SecondaryTextApiBinding(),
    val purposeOverrides: Map<SecondaryTextApiPurpose, SecondaryTextApiBinding> = emptyMap(),
)

/** 大纲幕状态。 */
enum class StoryActStatus(val labelZh: String, val wire: String) {
    PLANNED("待进行", "planned"),
    ACTIVE("进行中", "active"),
    COMPLETED("已完成", "completed");

    companion object {
        /** 按 name / wire / 中文标签宽松匹配，未识别回退 PLANNED。 */
        fun fromWire(raw: String?): StoryActStatus = entries.firstOrNull {
            it.name.equals(raw, ignoreCase = true) || it.wire.equals(raw, ignoreCase = true) || it.labelZh == raw
        } ?: PLANNED
    }
}

/** 小白板大纲单幕。 */
data class StoryOutlineAct(
    val id: String,
    val actNumber: Int,
    val title: String,
    val summary: String,
    val keyBeats: List<String> = emptyList(),
    val status: StoryActStatus = StoryActStatus.PLANNED,
)

/** 每聊天一份的小白板剧情大纲文档。 */
data class StoryOutlineDocument(
    val chatId: String,
    val premise: String = "",
    val acts: List<StoryOutlineAct> = emptyList(),
    val enabled: Boolean = false,
    val injectDepth: Int = 2,
    val updatedAtEpochMs: Long = 0L,
)

/** Ena 剧情规划器风格。 */
enum class EnaPlannerStyle(val labelZh: String, val directive: String) {
    TENSION_CONFLICT("张力冲突", "以冲突与对抗推进剧情，保持节奏紧凑"),
    EMOTIONAL_DEPTH("细腻情感", "深入角色情绪与关系变化，注重细腻刻画"),
    MYSTERY_FORESHADOW("悬疑伏笔", "埋设伏笔与悬念，逐步揭示真相"),
    SLICE_OF_LIFE("轻松日常", "轻松日常节奏，注重氛围与生活细节"),
    CUSTOM("自定义", ""),
}

/** Ena 剧情规划器全局配置。 */
data class EnaPlannerConfig(
    val enabled: Boolean = false,
    val style: EnaPlannerStyle = EnaPlannerStyle.TENSION_CONFLICT,
    val contextWindowFloors: Int = 8,
    val ignoreHiddenMessages: Boolean = true,
    val stripHtmlBlocks: Boolean = true,
    val maxContextChars: Int = 6000,
    val autoConsumeAfterTurn: Boolean = true,
    val customDirective: String = "",
)

/** 每聊天一份的 Ena 规划快照。 */
data class EnaPlanSnapshot(
    val chatId: String,
    val planText: String,
    val conflictPoints: List<String> = emptyList(),
    val foreshadowHooks: List<String> = emptyList(),
    val characterDirectives: List<String> = emptyList(),
    val activeForInjection: Boolean = false,
    val generatedAtEpochMs: Long = 0L,
)

/** 上下文过滤输入摘要：由调用方从聊天消息构造的纯数据视图。 */
data class CreativeMessageExcerpt(
    val role: String,
    val content: String,
    val hidden: Boolean = false,
)

/** 注入预览：协调者据此把确切提示块接入 ChatFacadeImpl。 */
data class CreativeInjectionPreview(
    val chatId: String,
    val outlineBlock: String = "",
    val enaBlock: String = "",
    val combinedPrompt: String = "",
    val hasActiveOutline: Boolean = false,
    val hasActiveEnaPlan: Boolean = false,
)

/** 小白X 剧情创作套件全局状态（单键持久化）。 */
data class XiaobaiCreativeState(
    val secondaryApiPresets: SecondaryTextApiPresets = SecondaryTextApiPresets(),
    val outlinesByChat: Map<String, StoryOutlineDocument> = emptyMap(),
    val enaConfig: EnaPlannerConfig = EnaPlannerConfig(),
    val enaPlansByChat: Map<String, EnaPlanSnapshot> = emptyMap(),
)

/** 剧情创作套件持久化端口；实现负责原子写入与容量上限。 */
interface XiaobaiCreativeStorePort {
    suspend fun load(): XiaobaiCreativeState
    suspend fun save(state: XiaobaiCreativeState)
}
