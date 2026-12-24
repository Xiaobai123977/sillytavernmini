package com.stmini.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.core.model.CharacterId
import com.stmini.core.model.DomainResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

object CharacterAvatarCache {
    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val characterVersions = ConcurrentHashMap<String, Long>()
    private val _invalidations = MutableStateFlow(0L)
    val invalidations: StateFlow<Long> = _invalidations.asStateFlow()

    fun key(characterId: CharacterId, revision: Long, hasAvatar: Boolean, targetPx: Int): String =
        "${characterId.value}:$revision:$hasAvatar:$targetPx:v${versionOf(characterId)}"

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }

    fun versionOf(characterId: CharacterId): Long = characterVersions[characterId.value] ?: 0L

    fun invalidate(characterId: CharacterId) {
        val prefix = "${characterId.value}:"
        cache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
        characterVersions[characterId.value] = (characterVersions[characterId.value] ?: 0L) + 1L
        _invalidations.value++
    }
}

private fun decodeSampledBitmap(bytes: ByteArray, targetPx: Int): Bitmap? {
    if (bytes.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    val safeTarget = targetPx.coerceAtLeast(64)
    while (bounds.outWidth / sample > safeTarget * 2 || bounds.outHeight / sample > safeTarget * 2) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}

@Composable
fun CharacterAvatar(
    container: StminiAppContainer,
    characterId: CharacterId?,
    name: String,
    revision: Long = 0L,
    hasAvatar: Boolean = false,
    size: Dp = 48.dp,
    width: Dp = size,
    height: Dp = size,
    shape: Shape = StminiShapes.Medium,
    targetPx: Int = 256,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val invalidationTick by CharacterAvatarCache.invalidations.collectAsState()
    val cacheKey = remember(characterId, revision, hasAvatar, targetPx, invalidationTick) {
        characterId?.let { CharacterAvatarCache.key(it, revision, hasAvatar, targetPx) }
    }

    val bitmap by produceState<Bitmap?>(
        initialValue = cacheKey?.let(CharacterAvatarCache::get),
        key1 = cacheKey,
        key2 = hasAvatar,
    ) {
        val cid = characterId
        val key = cacheKey
        if (cid == null || key == null || !hasAvatar) {
            value = null
            return@produceState
        }
        CharacterAvatarCache.get(key)?.let {
            value = it
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = (container.characterFacade.getAvatarBytes(cid) as? DomainResult.Ok)?.value
                    ?: return@withContext null
                decodeSampledBitmap(bytes, targetPx)?.also { decoded ->
                    CharacterAvatarCache.put(key, decoded)
                }
            }.getOrNull()
        }
    }

    val baseModifier = modifier
        .size(width = width, height = height)
        .clip(shape)
        .background(palette.surface)
        .border(1.dp, palette.hairline, shape)
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)

    if (bitmap != null) {
        Image(
            bitmap = bitmap!!.asImageBitmap(),
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = baseModifier,
        )
    } else {
        val monogram = name.trim().take(1).ifBlank { "?" }.uppercase()
        Box(modifier = baseModifier, contentAlignment = Alignment.Center) {
            Text(
                text = monogram,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Serif),
                color = palette.ink,
            )
        }
    }
}

@Composable
fun CharacterAvatarLightboxDialog(
    container: StminiAppContainer,
    characterId: CharacterId,
    name: String,
    revision: Long,
    hasAvatar: Boolean,
    onChangeAvatar: (() -> Unit)? = null,
    onClearAvatar: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val invalidationTick by CharacterAvatarCache.invalidations.collectAsState()
    val cacheKey = remember(characterId, revision, hasAvatar, invalidationTick) {
        CharacterAvatarCache.key(characterId, revision, hasAvatar, 1440)
    }
    val bitmap by produceState<Bitmap?>(
        initialValue = CharacterAvatarCache.get(cacheKey),
        key1 = cacheKey,
        key2 = hasAvatar,
    ) {
        if (!hasAvatar) {
            value = null
            return@produceState
        }
        CharacterAvatarCache.get(cacheKey)?.let {
            value = it
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = (container.characterFacade.getAvatarBytes(characterId) as? DomainResult.Ok)?.value
                    ?: return@withContext null
                decodeSampledBitmap(bytes, 1440)?.also { CharacterAvatarCache.put(cacheKey, it) }
            }.getOrNull()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = palette.canvas) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(name, style = MaterialTheme.typography.headlineSmall, color = palette.ink)
                    IconButton(onClick = onDismiss) {
                        Icon(StminiIcons.Close, contentDescription = "关闭", tint = palette.ink)
                    }
                }
                HairlineDivider()
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap!!.asImageBitmap(),
                            contentDescription = name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(StminiShapes.Large)
                                .background(palette.surface)
                                .border(1.dp, palette.hairline, StminiShapes.Large),
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(120.dp)
                                    .clip(StminiShapes.Large)
                                    .background(palette.surface)
                                    .border(1.dp, palette.hairline, StminiShapes.Large),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    name.trim().take(1).ifBlank { "?" }.uppercase(),
                                    style = MaterialTheme.typography.displayLarge,
                                    color = palette.ink,
                                )
                            }
                            Text("暂未设置头像", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                    }
                }
                if (onChangeAvatar != null || onClearAvatar != null) {
                    HairlineDivider()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (onChangeAvatar != null) {
                            PrimaryCtaButton("更换头像", onClick = onChangeAvatar, modifier = Modifier.weight(1f))
                        }
                        if (onClearAvatar != null && hasAvatar) {
                            SecondaryOutlineButton("恢复默认", onClick = onClearAvatar)
                        }
                    }
                }
            }
        }
    }
}
