package com.stmini.core.model

import kotlinx.coroutines.flow.StateFlow

/** 角色表情立绘展示模式。 */
enum class ExpressionDisplayMode(val labelZh: String) {
    OFF("关闭"),
    FLOATING("悬浮立绘"),
    VISUAL_NOVEL("视觉小说"),
}

/** SillyTavern 标准 18 种表情 + 中文标签与自定义情绪键支持。 */
object ExpressionCatalog {
    val standardEmotions: List<String> = listOf(
        "neutral",
        "joy",
        "sadness",
        "anger",
        "fear",
        "surprise",
        "love",
        "embarrassment",
        "amusement",
        "curiosity",
        "caring",
        "pride",
        "relief",
        "confusion",
        "nervousness",
        "annoyance",
        "excitement",
        "gratitude",
    )

    val labelsZh: Map<String, String> = mapOf(
        "neutral" to "平静",
        "joy" to "开心",
        "sadness" to "难过",
        "anger" to "生气",
        "fear" to "害怕",
        "surprise" to "惊讶",
        "love" to "喜爱",
        "embarrassment" to "害羞",
        "amusement" to "好笑",
        "curiosity" to "好奇",
        "caring" to "关心",
        "pride" to "得意",
        "relief" to "安心",
        "confusion" to "困惑",
        "nervousness" to "紧张",
        "annoyance" to "烦躁",
        "excitement" to "兴奋",
        "gratitude" to "感谢",
    )

    fun labelOf(emotion: String): String {
        val key = emotion.trim()
        return labelsZh[key] ?: key.ifBlank { "表情" }
    }
}

data class CharacterSpriteBinding(
    val characterId: String,
    val emotion: String,
    val blobKey: String,
    val fileName: String,
    val updatedAtEpochMs: Long,
)

data class ExpressionConfig(
    val displayMode: ExpressionDisplayMode = ExpressionDisplayMode.FLOATING,
    val defaultEmotion: String = "neutral",
    val autoDetectFromReply: Boolean = true,
    val spriteHeightDp: Int = 220,
    val spritesByCharacter: Map<String, Map<String, CharacterSpriteBinding>> = emptyMap(),
) {
    fun spritesFor(characterId: String): Map<String, CharacterSpriteBinding> =
        spritesByCharacter[characterId].orEmpty()
}

enum class AudioChannelKind(val labelZh: String) {
    BGM("背景音乐"),
    AMBIENT("环境音"),
}

enum class AudioRepeatMode(val labelZh: String) {
    LOOP_LIST("列表循环"),
    LOOP_ONE("单曲循环"),
    SHUFFLE("随机播放"),
    ONCE("播放一次"),
}

data class AudioTrackItem(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val blobKey: String? = null,
    val channel: AudioChannelKind = AudioChannelKind.BGM,
)

data class AudioChannelState(
    val channel: AudioChannelKind,
    val playing: Boolean = false,
    val muted: Boolean = false,
    val volume: Float = 0.65f,
    val repeatMode: AudioRepeatMode = AudioRepeatMode.LOOP_LIST,
    val currentIndex: Int = 0,
    val playlist: List<AudioTrackItem> = emptyList(),
    val lastError: String? = null,
) {
    val currentTrack: AudioTrackItem?
        get() = playlist.getOrNull(currentIndex)
}

data class AudioPlayerState(
    val bgm: AudioChannelState = AudioChannelState(AudioChannelKind.BGM),
    val ambient: AudioChannelState = AudioChannelState(AudioChannelKind.AMBIENT),
) {
    fun channel(kind: AudioChannelKind): AudioChannelState = when (kind) {
        AudioChannelKind.BGM -> bgm
        AudioChannelKind.AMBIENT -> ambient
    }

    fun withChannel(state: AudioChannelState): AudioPlayerState = when (state.channel) {
        AudioChannelKind.BGM -> copy(bgm = state)
        AudioChannelKind.AMBIENT -> copy(ambient = state)
    }
}

/** 双通道 BGM + 环境音播放器端口，UI、Tavern Helper api_audio 与 /audio slash 共用。 */
interface AudioPlayerPort {
    val state: StateFlow<AudioPlayerState>

    fun play(channel: AudioChannelKind, index: Int? = null)
    fun pause(channel: AudioChannelKind)
    fun stop(channel: AudioChannelKind)
    fun next(channel: AudioChannelKind)
    fun prev(channel: AudioChannelKind)
    fun setVolume(channel: AudioChannelKind, volume: Float)
    fun setMuted(channel: AudioChannelKind, muted: Boolean)
    fun setRepeatMode(channel: AudioChannelKind, mode: AudioRepeatMode)
    fun setPlaylist(channel: AudioChannelKind, tracks: List<AudioTrackItem>, autoPlay: Boolean = false)
    fun appendTrack(track: AudioTrackItem)
    fun removeTrack(channel: AudioChannelKind, trackId: String)

    /** 执行酒馆音频命令（play/pause/stop/next/prev/setVolume/setMuted/setRepeatMode/replaceList/appendList 等）。 */
    fun applyTavernAudioCommand(channel: AudioChannelKind, action: String, payloadJson: String): Boolean

    fun release()
}
