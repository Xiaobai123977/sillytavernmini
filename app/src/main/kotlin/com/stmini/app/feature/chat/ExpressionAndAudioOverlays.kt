package com.stmini.app.feature.chat

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.platform.AndroidBgmAmbientPlayer
import com.stmini.core.engine.expression.AudioTrackCodec
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 将立绘字节两次解码降采样到 <= 1280px，防止超大立绘 OOM。 */
fun decodeSpriteImageBitmap(bytes: ByteArray?, maxEdge: Int = 1280): ImageBitmap? {
    if (bytes == null || bytes.isEmpty()) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val rawW = bounds.outWidth.coerceAtLeast(1)
        val rawH = bounds.outHeight.coerceAtLeast(1)
        var sample = 1
        while ((rawW / sample > maxEdge || rawH / sample > maxEdge) && sample < 512) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }.getOrNull()
}

/** 聊天页角色表情立绘浮层：FLOATING 为暖象牙悬浮卡片，VISUAL_NOVEL 为底部宽横幅立绘。 */
@Composable
fun ChatExpressionSpriteOverlay(
    spriteBytes: ByteArray?,
    characterName: String,
    emotionLabel: String,
    displayMode: ExpressionDisplayMode,
    heightDp: Int,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (displayMode == ExpressionDisplayMode.OFF || spriteBytes == null || spriteBytes.isEmpty()) return
    val nonNullBytes = spriteBytes
    val cacheKey = remember(nonNullBytes) { nonNullBytes.contentHashCode() * 31L + nonNullBytes.size }
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = cacheKey) {
        value = withContext(Dispatchers.Default) { decodeSpriteImageBitmap(nonNullBytes, 1280) }
    }
    val palette = StminiThemeTokens.palette
    val safeHeight = heightDp.coerceIn(100, 640).dp

    when (displayMode) {
        ExpressionDisplayMode.FLOATING -> {
            Surface(
                modifier = modifier
                    .width(if (expanded) 240.dp else 156.dp)
                    .clip(StminiShapes.Large)
                    .clickable(onClick = onToggleExpanded),
                shape = StminiShapes.Large,
                color = palette.surface.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, palette.hairline),
                shadowElevation = 2.dp,
                tonalElevation = 0.dp,
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            characterName.ifBlank { "角色" },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            emotionLabel.ifBlank { "平静" },
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.clay,
                            maxLines = 1,
                        )
                    }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap!!,
                            contentDescription = "$characterName $emotionLabel 立绘",
                            modifier = Modifier.fillMaxWidth().height(if (expanded) safeHeight else (safeHeight * 0.68f)),
                            contentScale = ContentScale.Fit,
                        )
                    } else {
                        Box(
                            Modifier.fillMaxWidth().height(if (expanded) safeHeight else (safeHeight * 0.68f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("立绘载入中…", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                    }
                }
            }
        }
        ExpressionDisplayMode.VISUAL_NOVEL -> {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .background(Color(0x33FAF9F5)),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Surface(
                    modifier = Modifier.clickable(onClick = onToggleExpanded),
                    color = Color.Transparent,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Surface(
                            shape = StminiShapes.Pill,
                            color = palette.surface.copy(alpha = 0.92f),
                            border = BorderStroke(1.dp, palette.hairline),
                            modifier = Modifier.padding(bottom = 6.dp),
                        ) {
                            Text(
                                "$characterName · ${emotionLabel.ifBlank { "平静" }}",
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.ink,
                            )
                        }
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap!!,
                                contentDescription = "$characterName $emotionLabel 立绘",
                                modifier = Modifier
                                    .height(if (expanded) safeHeight else (safeHeight * 0.75f))
                                    .fillMaxWidth(),
                                contentScale = ContentScale.Fit,
                            )
                        }
                    }
                }
            }
        }
        ExpressionDisplayMode.OFF -> Unit
    }
}

/** 紧凑暖象牙迷你音频条：BGM 或环境音有曲目/播放时显示。 */
@Composable
fun ChatAudioMiniBar(
    state: AudioPlayerState,
    onToggleBgm: () -> Unit,
    onToggleAmbient: () -> Unit,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val showBgm = state.bgm.playlist.isNotEmpty() || state.bgm.playing
    val showAmbient = state.ambient.playlist.isNotEmpty() || state.ambient.playing
    if (!showBgm && !showAmbient) return

    Surface(
        modifier = modifier.clip(StminiShapes.Pill).clickable(onClick = onOpenPlayer),
        shape = StminiShapes.Pill,
        color = palette.surface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, palette.hairline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(StminiIcons.Volume, contentDescription = "音频", tint = palette.clay, modifier = Modifier.size(16.dp))
            if (showBgm) {
                Text(
                    (if (state.bgm.playing) "♪ " else "Ⅱ ") + (state.bgm.currentTrack?.title ?: "BGM"),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.bgm.playing) palette.ink else palette.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 130.dp).clickable(onClick = onToggleBgm),
                )
            }
            if (showBgm && showAmbient) {
                Text("·", color = palette.tertiary, style = MaterialTheme.typography.labelMedium)
            }
            if (showAmbient) {
                Text(
                    "环境" + (if (state.ambient.playing) " ♪" else " Ⅱ"),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.ambient.playing) palette.ink else palette.tertiary,
                    modifier = Modifier.clickable(onClick = onToggleAmbient),
                )
            }
        }
    }
}

/** 双通道（背景音乐 + 环境音）完整播放控制面板：列表、URL 添加、本地导入、播放/切歌/循环、音量与静音。 */
@Composable
fun AudioPlayerControlPanel(
    player: AudioPlayerPort,
    onImportLocalTrack: (AudioChannelKind) -> Unit = {},
    onNotify: (String, Boolean) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by player.state.collectAsState()
    var selectedChannel by remember { mutableStateOf(AudioChannelKind.BGM) }
    var showUrlDialog by remember { mutableStateOf(false) }

    val localAudioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val androidPlayer = player as? AndroidBgmAmbientPlayer
        if (uri != null && androidPlayer != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { readAudioUriCapped(context, uri) }
                if (bytes == null) {
                    onNotify("音频读取失败或超过 32 MiB 上限", true)
                } else {
                    val name = queryDisplayName(context, uri.toString()) ?: "本地音频.mp3"
                    when (val r = androidPlayer.saveLocalTrack(selectedChannel, name, bytes, autoPlay = true)) {
                        is DomainResult.Ok -> onNotify("已添加并播放：${r.value.title}", false)
                        is DomainResult.Err -> onNotify(r.error.message, true)
                    }
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SunkenSegmentedBar(
            items = listOf(AudioChannelKind.BGM.labelZh, AudioChannelKind.AMBIENT.labelZh),
            selectedIndex = if (selectedChannel == AudioChannelKind.BGM) 0 else 1,
            onSelect = { idx -> selectedChannel = if (idx == 0) AudioChannelKind.BGM else AudioChannelKind.AMBIENT },
        )

        val channelState = state.channel(selectedChannel)
        EditorialCard(contentPadding = PaddingValues(12.dp), backgroundColor = palette.surfaceSunk) {
            Text(
                channelState.currentTrack?.title ?: "未选择曲目",
                style = MaterialTheme.typography.titleSmall,
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                (if (channelState.playing) "正在播放" else "已暂停") + " · ${channelState.playlist.size} 首 · ${channelState.repeatMode.labelZh}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.tertiary,
            )
            channelState.lastError?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = palette.danger)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SecondaryOutlineButton("上一首", onClick = { player.prev(selectedChannel) }, modifier = Modifier.weight(1f), enabled = channelState.playlist.isNotEmpty())
                PrimaryCtaButton(
                    text = if (channelState.playing) "暂停" else "播放",
                    onClick = { if (channelState.playing) player.pause(selectedChannel) else player.play(selectedChannel) },
                    modifier = Modifier.weight(1f),
                    enabled = channelState.playlist.isNotEmpty(),
                )
                SecondaryOutlineButton("下一首", onClick = { player.next(selectedChannel) }, modifier = Modifier.weight(1f), enabled = channelState.playlist.isNotEmpty())
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    StminiIcons.Volume,
                    contentDescription = "音量",
                    tint = if (channelState.muted) palette.tertiary else palette.clay,
                    modifier = Modifier.size(18.dp).clickable { player.setMuted(selectedChannel, !channelState.muted) },
                )
                Slider(
                    value = channelState.volume,
                    onValueChange = { v -> player.setVolume(selectedChannel, v) },
                    modifier = Modifier.weight(1f),
                )
                Text("${(channelState.volume * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AudioRepeatMode.entries.forEach { mode ->
                    SunkenChip(
                        text = mode.labelZh,
                        selected = channelState.repeatMode == mode,
                        onClick = { player.setRepeatMode(selectedChannel, mode) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SecondaryOutlineButton("添加 URL", onClick = { showUrlDialog = true }, modifier = Modifier.weight(1f))
                SecondaryOutlineButton(
                    "导入本地",
                    onClick = {
                        if (player is AndroidBgmAmbientPlayer) localAudioLauncher.launch(arrayOf("audio/*"))
                        else onImportLocalTrack(selectedChannel)
                    },
                    modifier = Modifier.weight(1f),
                )
                SecondaryOutlineButton("静音", onClick = { player.setMuted(selectedChannel, !channelState.muted) }, modifier = Modifier.weight(1f))
            }
        }

        if (channelState.playlist.isEmpty()) {
            Text("播放列表为空，可添加网络 URL 或从本地导入音频。", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
        } else {
            channelState.playlist.forEachIndexed { index, track ->
                val active = channelState.currentIndex == index
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(StminiShapes.Medium)
                        .background(if (active) palette.surfaceSunk else palette.surface)
                        .border(1.dp, palette.hairline, StminiShapes.Medium)
                        .clickable {
                            player.play(selectedChannel, index)
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("${index + 1}", style = MaterialTheme.typography.labelMedium, color = if (active) palette.clay else palette.tertiary)
                    Column(Modifier.weight(1f)) {
                        Text(track.title, style = MaterialTheme.typography.bodyMedium, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (track.blobKey != null) "本地音频" else track.sourceUrl,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        StminiIcons.Trash,
                        contentDescription = "移除曲目",
                        tint = palette.tertiary,
                        modifier = Modifier.size(18.dp).clickable {
                            player.removeTrack(selectedChannel, track.id)
                            onNotify("已移除 ${track.title}", false)
                        },
                    )
                }
            }
        }
    }

    if (showUrlDialog) {
        var urlText by remember { mutableStateOf("") }
        var titleText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showUrlDialog = false },
            containerColor = StminiThemeTokens.palette.surface,
            title = { Text("添加音频 URL · ${selectedChannel.labelZh}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    EditorialTextField(urlText, { urlText = it }, label = "音频地址", placeholder = "https://example.com/song.mp3")
                    EditorialTextField(titleText, { titleText = it }, label = "标题（可选）", placeholder = "留空则自动从链接提取")
                }
            },
            confirmButton = {
                PrimaryCtaButton("添加并播放", onClick = {
                    val url = urlText.trim()
                    if (url.isEmpty()) {
                        onNotify("请输入音频 URL", true)
                        return@PrimaryCtaButton
                    }
                    val track = AudioTrackItem(
                        id = "url_${url.hashCode()}_${System.currentTimeMillis()}",
                        title = titleText.trim().ifBlank { AudioTrackCodec.titleFromUrl(url) },
                        sourceUrl = url,
                        channel = selectedChannel,
                    )
                    player.appendTrack(track)
                    val idx = player.state.value.channel(selectedChannel).playlist.indexOfFirst { it.id == track.id }
                    player.play(selectedChannel, if (idx >= 0) idx else null)
                    showUrlDialog = false
                    onNotify("已添加并播放 $url", false)
                })
            },
            dismissButton = {
                SecondaryOutlineButton("取消", onClick = { showUrlDialog = false })
            },
        )
    }
}

private suspend fun readAudioUriCapped(context: android.content.Context, uri: android.net.Uri, maxBytes: Int = 32 * 1024 * 1024): ByteArray? =
    withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

private fun queryDisplayName(context: android.content.Context, uriStr: String): String? {
    val uri = runCatching { android.net.Uri.parse(uriStr) }.getOrNull() ?: return null
    return runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
}
