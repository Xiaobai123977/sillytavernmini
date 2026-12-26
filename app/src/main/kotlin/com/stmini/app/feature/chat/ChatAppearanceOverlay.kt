package com.stmini.app.feature.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.platform.ChatBackgroundBinding
import com.stmini.app.theme.StminiThemeTokens

/** 背景解码上限边长：超过则按比例降采样，保证低内存设备不会 OOM。 */
private const val MAX_BACKGROUND_EDGE_PX = 1920

/** FNV-1a 内容哈希，用于 remember 缓存键。 */
internal fun backgroundContentHash(bytes: ByteArray): String {
    var hash = -3750763034362895579L
    for (b in bytes) {
        hash = hash xor (b.toInt() and 0xFF).toLong()
        hash *= 1099511628211L
    }
    return "%016x".format(hash)
}

/**
 * 安全降采样解码背景图为 ImageBitmap。失败返回 null（不崩溃）。
 * 使用 BitmapFactory.Options.inSampleSize 两次解码避免整图载入内存。
 */
internal fun decodeBackgroundImageBitmap(bytes: ByteArray?): ImageBitmap? {
    if (bytes == null || bytes.isEmpty()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            // 降采样：任一边超过 1920px 即翻倍 inSampleSize，避免大壁纸整图载入内存。
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_BACKGROUND_EDGE_PX / 2 &&
                maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_BACKGROUND_EDGE_PX
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }
    }.getOrNull()
}

/**
 * 聊天背景层：渲染在聊天列表背后的降采样背景图 + 暖色 scrim，可配置不透明度与模糊(dp 由调用方处理)。
 * 按 blobKey (内容哈希) remember 缓存，避免重组重复解码。
 */
@Composable
fun ChatBackgroundLayer(
    backgroundBytes: ByteArray?,
    opacity: Float,
    blurDp: Float,
    modifier: Modifier = Modifier,
    blobKey: String? = null,
) {
    val cacheKey = blobKey ?: backgroundBytes?.let { backgroundContentHash(it) }
    val image = remember(cacheKey) { decodeBackgroundImageBitmap(backgroundBytes) }
    if (image == null) return
    val safeOpacity = opacity.coerceIn(0.02f, 0.95f)
    Box(modifier.fillMaxSize()) {
        Image(
            bitmap = image,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
            alpha = safeOpacity,
        )
        // 暖色 scrim 保证前景文字对比度
        Box(Modifier.fillMaxSize().background(Color(0x14D97757)))
    }
}

/** 背景样式调节结果。 */
data class ChatBackgroundEditState(
    val opacity: Float,
    val blurDp: Float,
)

/**
 * 聊天背景选择与调节对话框（中文）。
 * 支持查看当前绑定、调节不透明度/模糊、重置为全局背景。
 * 图片选择由外部 SAF launcher 完成后通过 onPickImage 回调触发。
 */
@Composable
fun ChatBackgroundPickerDialog(
    scopeLabel: String,
    currentBinding: ChatBackgroundBinding?,
    globalBinding: ChatBackgroundBinding?,
    onDismiss: () -> Unit,
    onPickImage: () -> Unit,
    onClear: () -> Unit,
    onStyleChange: (opacity: Float, blurDp: Float) -> Unit,
    onResetToGlobal: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var opacity by remember(currentBinding?.blobKey) { mutableStateOf((currentBinding?.opacity ?: 0.28f).coerceIn(0.05f, 0.85f)) }
    var blurDp by remember(currentBinding?.blobKey) { mutableStateOf((currentBinding?.blurDp ?: 0f).coerceIn(0f, 20f)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        titleContentColor = palette.ink,
        textContentColor = palette.secondary,
        title = { Text("聊天背景 · $scopeLabel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (currentBinding != null) {
                    Text("当前：${currentBinding.displayName}", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                } else if (globalBinding != null) {
                    Text("未设置本作用域背景，正在继承全局「${globalBinding.displayName}」。", style = MaterialTheme.typography.bodyMedium, color = palette.secondary)
                } else {
                    Text("尚未设置任何背景图。", style = MaterialTheme.typography.bodyMedium, color = palette.tertiary)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onPickImage) { Text(if (currentBinding == null) "选择背景图" else "更换背景图") }
                    if (currentBinding != null) {
                        TextButton(onClick = onClear) { Text("清除本作用域") }
                    }
                    if (currentBinding != null && globalBinding != null) {
                        TextButton(onClick = onResetToGlobal) { Text("恢复继承全局") }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text("不透明度：${(opacity * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = opacity,
                    onValueChange = {
                        opacity = it.coerceIn(0.05f, 0.85f)
                        onStyleChange(opacity, blurDp)
                    },
                    valueRange = 0.05f..0.85f,
                    colors = SliderDefaults.colors(thumbColor = palette.clay, activeTrackColor = palette.clay, inactiveTrackColor = palette.surfaceSunk),
                )

                Text("模糊强度：${blurDp.toInt()}dp", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                Slider(
                    value = blurDp,
                    onValueChange = {
                        blurDp = it.coerceIn(0f, 20f)
                        onStyleChange(opacity, blurDp)
                    },
                    valueRange = 0f..20f,
                    colors = SliderDefaults.colors(thumbColor = palette.clay, activeTrackColor = palette.clay, inactiveTrackColor = palette.surfaceSunk),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = palette.ink) }
        },
    )
}
