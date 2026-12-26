package com.stmini.app.platform

import com.stmini.core.engine.expression.ExpressionClassifier
import com.stmini.core.engine.expression.ExpressionConfigCodec
import com.stmini.core.model.CharacterSpriteBinding
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExpressionConfig
import com.stmini.core.model.ExpressionDisplayMode
import com.stmini.core.storage.store.RecoverableBlobStore
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 角色表情立绘存储：config 键 expressions_config + blob 前缀 char_sprite:。
 * 立绘单张上限 12 MiB，替换/删除自动清理无引用孤儿 blob，随 ZipBackupService 备份。
 */
class ExpressionSpriteStore(
    private val blobStore: RecoverableBlobStore,
    private val clock: Clock = object : Clock { override fun nowEpochMs() = System.currentTimeMillis() },
) {
    private val lock = ReentrantLock()
    private val _config = MutableStateFlow(load())
    val config: StateFlow<ExpressionConfig> = _config.asStateFlow()

    fun reload() {
        lock.withLock { _config.value = load() }
    }

    fun setDisplayMode(mode: ExpressionDisplayMode): DomainResult<ExpressionConfig> =
        commit { it.copy(displayMode = mode) }

    fun setAutoDetect(enabled: Boolean): DomainResult<ExpressionConfig> =
        commit { it.copy(autoDetectFromReply = enabled) }

    fun setDefaultEmotion(emotion: String): DomainResult<ExpressionConfig> {
        val clean = emotion.trim().ifBlank { "neutral" }
        return commit { it.copy(defaultEmotion = clean) }
    }

    fun setSpriteHeightDp(heightDp: Int): DomainResult<ExpressionConfig> =
        commit { it.copy(spriteHeightDp = heightDp.coerceIn(80, 640)) }

    fun saveSprite(
        characterId: String,
        emotion: String,
        fileName: String,
        bytes: ByteArray,
    ): DomainResult<CharacterSpriteBinding> {
        val charKey = characterId.trim()
        val emotionKey = normalizeEmotionKey(emotion)
        if (charKey.isEmpty()) return DomainResult.Err(DomainError.Validation("sprite_char_blank", "角色 ID 不能为空"))
        if (emotionKey.isEmpty()) return DomainResult.Err(DomainError.Validation("sprite_emotion_blank", "表情名称不能为空"))
        if (bytes.isEmpty()) return DomainResult.Err(DomainError.Validation("sprite_empty", "立绘图片内容为空"))
        if (bytes.size > MAX_SPRITE_BYTES) {
            return DomainResult.Err(DomainError.Validation("sprite_too_large", "立绘图片不能超过 12 MiB 上限"))
        }
        val blobKey = "$BLOB_KEY_PREFIX${UUID.randomUUID()}"
        val binding = CharacterSpriteBinding(
            characterId = charKey,
            emotion = emotionKey,
            blobKey = blobKey,
            fileName = fileName.take(120).ifBlank { "$emotionKey.png" },
            updatedAtEpochMs = clock.nowEpochMs(),
        )
        val replaced = mutableListOf<String>()
        try {
            blobStore.put(blobKey, bytes)
            val result = commit { current ->
                val byChar = LinkedHashMap(current.spritesByCharacter[charKey].orEmpty())
                byChar[emotionKey]?.let { replaced += it.blobKey }
                byChar[emotionKey] = binding
                val nextMap = LinkedHashMap(current.spritesByCharacter)
                nextMap[charKey] = byChar.toMap()
                current.copy(spritesByCharacter = nextMap)
            }
            if (result is DomainResult.Err) {
                runCatching { blobStore.remove(blobKey) }
                return result
            }
        } catch (failure: Exception) {
            runCatching { blobStore.remove(blobKey) }
            return DomainResult.Err(DomainError.IntegrityFailed("sprite_save_failed", failure.message ?: "立绘保存失败"))
        }
        cleanupUnreferenced(replaced)
        return DomainResult.Ok(binding)
    }

    fun deleteSprite(characterId: String, emotion: String): DomainResult<ExpressionConfig> {
        val charKey = characterId.trim()
        val targetEmotion = emotion.trim()
        val replaced = mutableListOf<String>()
        val result = commit { current ->
            val existing = current.spritesByCharacter[charKey].orEmpty()
            val removed = existing[targetEmotion]
                ?: existing.entries.firstOrNull { it.key.equals(targetEmotion, ignoreCase = true) }?.value
                ?: return@commit current
            removed.let { replaced += it.blobKey }
            val nextChar = LinkedHashMap(existing).apply {
                keys.firstOrNull { it.equals(targetEmotion, ignoreCase = true) }?.let { remove(it) }
            }
            val nextMap = LinkedHashMap(current.spritesByCharacter)
            if (nextChar.isEmpty()) nextMap.remove(charKey) else nextMap[charKey] = nextChar.toMap()
            current.copy(spritesByCharacter = nextMap)
        }
        if (result is DomainResult.Ok) cleanupUnreferenced(replaced)
        return result
    }

    fun readSpriteBytes(blobKey: String): ByteArray? {
        if (!blobKey.startsWith(BLOB_KEY_PREFIX)) return null
        return runCatching { blobStore.read(blobKey) }.getOrNull()
    }

    /** 解析立绘：指定情绪精确命中 > 默认表情 > neutral > 该角色首张立绘。严格按 characterId 隔离。 */
    fun resolveSprite(characterId: String, detectedEmotion: String): CharacterSpriteBinding? {
        val charKey = characterId.trim()
        if (charKey.isEmpty()) return null
        val byEmotion = _config.value.spritesByCharacter[charKey].orEmpty()
        if (byEmotion.isEmpty()) return null
        val normalized = ExpressionClassifier.normalizeEmotion(detectedEmotion, byEmotion.keys) ?: detectedEmotion.trim()
        byEmotion[normalized]?.let { return it }
        byEmotion.entries.firstOrNull { it.key.equals(normalized, ignoreCase = true) }?.let { return it.value }
        val defaultKey = _config.value.defaultEmotion
        byEmotion[defaultKey]?.let { return it }
        byEmotion["neutral"]?.let { return it }
        return byEmotion.values.firstOrNull()
    }

    fun referencedBlobKeys(): Set<String> {
        val current = _config.value
        return buildSet {
            current.spritesByCharacter.values.forEach { byEmotion ->
                byEmotion.values.forEach { add(it.blobKey) }
            }
        }
    }

    private fun normalizeEmotionKey(raw: String): String {
        val trimmed = raw.trim()
        return ExpressionClassifier.normalizeEmotion(trimmed) ?: trimmed
    }

    private fun load(): ExpressionConfig {
        val bytes = runCatching { blobStore.read(CONFIG_KEY) }.getOrNull() ?: return ExpressionConfig()
        return runCatching { ExpressionConfigCodec.decode(String(bytes, Charsets.UTF_8)) }.getOrDefault(ExpressionConfig())
    }

    private fun commit(transform: (ExpressionConfig) -> ExpressionConfig): DomainResult<ExpressionConfig> {
        return try {
            lock.withLock {
                val candidate = transform(_config.value)
                blobStore.put(CONFIG_KEY, ExpressionConfigCodec.encode(candidate).toByteArray(Charsets.UTF_8))
                _config.value = candidate
                DomainResult.Ok(candidate)
            }
        } catch (failure: Exception) {
            DomainResult.Err(DomainError.IntegrityFailed("expressions_config_write_failed", failure.message ?: "表情配置保存失败"))
        }
    }

    private fun cleanupUnreferenced(candidates: Collection<String>) {
        val referenced = referencedBlobKeys()
        candidates.filter { it.startsWith(BLOB_KEY_PREFIX) && it !in referenced }.distinct()
            .forEach { key -> runCatching { blobStore.remove(key) } }
    }

    companion object {
        const val CONFIG_KEY = "expressions_config"
        const val BLOB_KEY_PREFIX = "char_sprite:"
        const val MAX_SPRITE_BYTES: Int = 12 * 1024 * 1024
    }
}
