package com.stmini.app.feature.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.ConfirmDeleteDialog
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.StminiIcons
import com.stmini.app.ui.formatDecimal
import com.stmini.app.ui.labelZh
import com.stmini.core.model.DomainResult
import com.stmini.core.model.FloorImageRecord
import com.stmini.core.model.ImageGenConfig
import com.stmini.core.model.ImageRecordStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberDecodedMediaBitmap(
    container: StminiAppContainer,
    mediaId: String?,
): ImageBitmap? {
    val state = produceState<ImageBitmap?>(initialValue = null, key1 = mediaId) {
        if (mediaId.isNullOrBlank()) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val bytes = (container.mediaAttachmentStore.get(mediaId) as? DomainResult.Ok)?.value ?: return@withContext null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
    }
    return state.value
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun FloorImageCard(
    container: StminiAppContainer,
    record: FloorImageRecord,
    config: ImageGenConfig,
    onOpenLightbox: (FloorImageRecord) -> Unit,
    onCancel: (String) -> Unit,
    onRetry: (String) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val maxWidthFraction = when {
        config.immersiveDisplay -> 1f
        config.displaySize.equals("small", true) -> 0.56f
        config.displaySize.equals("large", true) -> 0.96f
        else -> 0.78f
    }
    val shape = StminiShapes.Large
    Box(
        modifier = Modifier
            .fillMaxWidth(maxWidthFraction)
            .clip(shape)
            .background(palette.surface)
            .border(1.dp, palette.hairline, shape),
    ) {
        when (record.status) {
            ImageRecordStatus.READY -> {
                val bitmap = rememberDecodedMediaBitmap(container, record.mediaId)
                Column {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = record.prompt.take(60),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = if (config.immersiveDisplay) 520.dp else 360.dp)
                                .background(palette.surfaceSunk)
                                .clickable { onOpenLightbox(record) },
                        )
                    } else if (record.missingMedia || !record.mediaId.isNullOrBlank()) {
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = 140.dp).background(palette.surfaceSunk).padding(14.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("本地图片文件缺失，可一键重新绘制", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                            SecondaryOutlineButton("一键重新生成", onClick = { onRetry(record.id) })
                        }
                    } else {
                        Box(
                            Modifier.fillMaxWidth().height(160.dp).background(palette.surfaceSunk),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("图片加载中…", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                        }
                    }
                    if (!config.immersiveDisplay) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                record.meta?.model?.ifBlank { record.meta?.backend?.name } ?: "配图",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.tertiary,
                            )
                            Text(
                                "查看配方",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.secondary,
                                modifier = Modifier.clickable { onOpenLightbox(record) },
                            )
                        }
                    }
                }
            }
            ImageRecordStatus.QUEUED, ImageRecordStatus.GENERATING -> {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = palette.ink,
                        trackColor = palette.surfaceSunk,
                    )
                    Text(
                        if (record.status == ImageRecordStatus.QUEUED) "排队等待出图…" else "正在绘制配图…",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.secondary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onCancel(record.id) }) {
                        Text("取消", color = palette.secondary, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            ImageRecordStatus.FAILED -> {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("出图失败", style = MaterialTheme.typography.labelLarge, color = palette.danger)
                    if (!record.errorMessage.isNullOrBlank()) {
                        Text(record.errorMessage.orEmpty(), style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("重试", onClick = { onRetry(record.id) })
                        SecondaryOutlineButton("详情", onClick = { onOpenLightbox(record) })
                    }
                }
            }
            ImageRecordStatus.CANCELLED -> {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("已取消绘制", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    SecondaryOutlineButton("重绘", onClick = { onRetry(record.id) })
                }
            }
        }
        if (record.comicLayout != null || !record.anchorExcerpt.isNullOrBlank()) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (record.comicLayout != null) {
                    SecondaryOutlineButton("分镜预览/编辑", onClick = { BaiBaiImageHost.openComicEditor(record.id) })
                }
                if (!record.anchorExcerpt.isNullOrBlank()) {
                    val anchorLabel = record.anchorOffset?.let { "@$it" } ?: ""
                    SecondaryOutlineButton("片段锚点 $anchorLabel", onClick = {
                        BaiBaiImageHost.openFocusedExcerpt(record.chatId, record.messageId, record.anchorExcerpt.orEmpty(), record.anchorExcerpt.orEmpty())
                    })
                }
            }
        }
    }
}

/** One-click scan + regenerate banner for missing floor image files in a chat. */
@Composable
internal fun MissingMediaIndicatorBar(
    container: StminiAppContainer,
    chatId: com.stmini.core.model.ChatId,
    onMessage: (String, Boolean) -> Unit = { _, _ -> },
) {
    val scope = rememberCoroutineScope()
    var report by remember(chatId) { mutableStateOf<com.stmini.core.model.MissingImageMediaReport?>(null) }
    var scanning by remember(chatId) { mutableStateOf(false) }
    LaunchedEffect(chatId) {
        scanning = true
        (container.imageGenFacade.scanMissingMedia(chatId) as? DomainResult.Ok)?.value?.let { report = it }
        scanning = false
    }
    val current = report ?: return
    if (!current.hasMissing) return
    Column(
        Modifier.fillMaxWidth().clip(StminiShapes.Large)
            .background(StminiThemeTokens.palette.surface).border(1.dp, StminiThemeTokens.palette.hairline, StminiShapes.Large)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("检测到 ${current.missingCount} 张配图文件已丢失", style = MaterialTheme.typography.bodySmall, color = StminiThemeTokens.palette.secondary)
        SecondaryOutlineButton(
            if (scanning) "处理中…" else "一键重绘全部缺失配图",
            onClick = {
                scanning = true
                scope.launch {
                    try {
                        var okCount = 0
                        current.missingRecords.forEach { rec ->
                            val r = container.imageGenFacade.regenerate(rec.id)
                            if (r is DomainResult.Ok) okCount++
                        }
                        (container.imageGenFacade.scanMissingMedia(chatId) as? DomainResult.Ok)?.value?.let { report = it }
                        onMessage("已重绘 $okCount/${current.missingRecords.size} 张缺失配图", okCount == 0)
                    } finally { scanning = false }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImageLightboxDialog(
    container: StminiAppContainer,
    record: FloorImageRecord,
    onDismiss: () -> Unit,
    onSaveToSaf: (FloorImageRecord) -> Unit,
    onRegenerate: (FloorImageRecord) -> Unit,
    onEditAndRegenerate: (FloorImageRecord, String, String) -> Unit,
    onRewritePrompt: (FloorImageRecord) -> Unit,
    onDeleteSingle: (FloorImageRecord) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val bitmap = rememberDecodedMediaBitmap(container, record.mediaId)
    var editing by remember(record.id) { mutableStateOf(false) }
    var promptDraft by remember(record.id) { mutableStateOf(record.prompt) }
    var nlDraft by remember(record.id) { mutableStateOf(record.nl) }
    var confirmDelete by remember(record.id) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = palette.canvas,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("配图详情 · 候选 #${record.swipeIndex + 1}", style = MaterialTheme.typography.titleMedium, color = palette.ink)
                    IconButton(onClick = onDismiss) {
                        Icon(StminiIcons.Close, contentDescription = "关闭", tint = palette.ink)
                    }
                }
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = record.prompt.take(60),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(StminiShapes.Large)
                                .background(palette.surfaceSunk)
                                .border(1.dp, palette.hairline, StminiShapes.Large),
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (record.mediaId != null) SecondaryOutlineButton("保存图片", onClick = { onSaveToSaf(record) })
                        SecondaryOutlineButton("同词重绘", onClick = { onRegenerate(record); onDismiss() })
                        SecondaryOutlineButton(if (editing) "收起编辑" else "改词重绘", onClick = { editing = !editing })
                        SecondaryOutlineButton("AI 重写", onClick = { onRewritePrompt(record); onDismiss() })
                        SecondaryOutlineButton("删除单图", onClick = { confirmDelete = true }, destructive = true)
                    }
                    if (editing) {
                        EditorialTextField(promptDraft, { promptDraft = it }, label = "正向提示词", singleLine = false, minLines = 3, maxLines = 8)
                        EditorialTextField(nlDraft, { nlDraft = it }, label = "Natural Language", singleLine = false, minLines = 2, maxLines = 6)
                        Button(
                            onClick = { onEditAndRegenerate(record, promptDraft, nlDraft); onDismiss() },
                            colors = ButtonDefaults.buttonColors(containerColor = palette.cta, contentColor = palette.ctaInk),
                            shape = StminiShapes.Pill,
                        ) { Text("应用并重绘") }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Large)
                            .background(palette.surface)
                            .border(1.dp, palette.hairline, StminiShapes.Large)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("配方信息", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
                        val meta = record.meta
                        if (meta != null) {
                            Text("后端：${meta.backend.labelZh()} · 模型：${meta.model.ifBlank { "-" }}", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                            Text("采样：${meta.sampler.ifBlank { "-" }} · 步数：${meta.steps} · 引导系数：${formatDecimal(meta.scale)}", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        }
                        Text("随机种子：${record.seed} · 画幅：${record.orientation.labelZh()}", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        Text("正向提示词", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        Text(record.prompt.ifBlank { "（空）" }, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                        if (record.nl.isNotBlank()) {
                            Text("NL", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            Text(record.nl, style = MaterialTheme.typography.bodySmall, color = palette.ink)
                        }
                        if (record.negative.isNotBlank()) {
                            Text("负面提示词", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            Text(record.negative, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }

    if (confirmDelete) {
        ConfirmDeleteDialog(
            title = "删除该配图？",
            message = "只会删除这一张楼层配图及其本地图片文件，不会影响聊天记录或其他配图。",
            onConfirm = {
                confirmDelete = false
                onDeleteSingle(record)
                onDismiss()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}
