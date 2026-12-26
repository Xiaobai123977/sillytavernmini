package com.stmini.app.feature.resources

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.chat.ImageLightboxDialog
import com.stmini.app.feature.chat.rememberDecodedMediaBitmap
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun naiVibeModelKey(model: String): String = when {
    model.contains("nai-diffusion-5-full") -> "v5full"
    model.contains("nai-diffusion-5-curated") -> "v5curated"
    model.contains("4-5-curated") -> "v4-5curated"
    model.contains("4-5-full") -> "v4-5full"
    else -> "v4-5full"
}

@Composable
internal fun BaiBaiCenterSection(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val imageConfig by container.imageGenFacade.config.collectAsState()
    val globalAppearances by container.imageGenFacade.globalAppearances.collectAsState()
    val floorImagesMap by container.imageGenFacade.floorImages.collectAsState()
    val activeSession by container.chatFacade.activeSession.collectAsState()

    var subTab by remember { mutableStateOf(0) } // 0 = Appearances, 1 = Artists & Refs, 2 = Gallery
    var appearanceScope by remember { mutableStateOf(0) } // 0 = Global, 1 = Current Chat
    var chatAppearances by remember { mutableStateOf<List<CharAppearanceEntry>>(emptyList()) }
    var editingAppearance by remember { mutableStateOf<CharAppearanceEntry?>(null) }
    var creatingAppearance by remember { mutableStateOf(false) }
    var historyAppearance by remember { mutableStateOf<CharAppearanceEntry?>(null) }

    var editingArtist by remember { mutableStateOf<ArtistPreset?>(null) }
    var creatingArtist by remember { mutableStateOf(false) }
    var pickTarget by remember { mutableStateOf<String?>(null) } // "vibe" or "precise"
    var lightboxRecord by remember { mutableStateOf<FloorImageRecord?>(null) }
    var pendingSaveImage by remember { mutableStateOf<FloorImageRecord?>(null) }
    var showZhihuijiImport by remember { mutableStateOf(false) }

    val saveImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val rec = pendingSaveImage
        pendingSaveImage = null
        val mediaId = rec?.mediaId ?: return@rememberLauncherForActivityResult
        if (uri != null) scope.launch {
            val bytes = withContext(Dispatchers.IO) { (container.mediaAttachmentStore.get(mediaId) as? DomainResult.Ok)?.value }
            val ok = bytes != null && withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "w")?.use { it.write(bytes) } }.isSuccess
            }
            onMessage(if (ok) "图片已保存" else "保存失败", !ok)
        }
    }

    val refImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = pickTarget
        pickTarget = null
        if (uri != null && target != null) scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null || bytes.isEmpty()) { onMessage("读取图片失败", true); return@launch }
            val mediaId = "ref-${UUID.randomUUID()}"
            when (val stored = container.mediaAttachmentStore.put(mediaId, bytes)) {
                is DomainResult.Err -> { onMessage(stored.error.message, true); return@launch }
                is DomainResult.Ok -> Unit
            }
            val nextCfg = if (target == "vibe") {
                val item = NaiVibeItem("vibe-${UUID.randomUUID().toString().take(8)}", "Vibe ${imageConfig.vibes.size + 1}", mediaId)
                imageConfig.copy(vibes = imageConfig.vibes + item)
            } else {
                val item = NaiPreciseRefItem("pref-${UUID.randomUUID().toString().take(8)}", "参考图 ${imageConfig.preciseReferences.size + 1}", mediaId)
                imageConfig.copy(preciseReferences = imageConfig.preciseReferences + item)
            }
            container.imageGenFacade.saveConfig(nextCfg)
            onMessage(if (target == "vibe") "已添加 Vibe 图片，请点击「编码」" else "已添加精准参考图", false)
        }
    }

    suspend fun reloadChatAppearances() {
        chatAppearances = activeSession?.summary?.id?.let { container.imageGenRepository.chatAppearances(it) }.orEmpty()
    }
    LaunchedEffect(activeSession?.summary?.id, appearanceScope) { reloadChatAppearances() }

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SunkenSegmentedBar(
            items = listOf("角色外貌库", "画师串与参考图", "图库总览"),
            selectedIndex = subTab,
            onSelect = { subTab = it },
        )

        when (subTab) {
            0 -> {
                SunkenSegmentedBar(
                    items = listOf("全局冻结 (${globalAppearances.size})", "当前聊天 (${chatAppearances.size})"),
                    selectedIndex = appearanceScope,
                    onSelect = { appearanceScope = it },
                )
                val list = if (appearanceScope == 0) globalAppearances else chatAppearances
                if (appearanceScope == 1 && activeSession == null) {
                    EditorialCard { Text("请先在对话页打开会话", style = MaterialTheme.typography.bodySmall, color = palette.secondary) }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryCtaButton("新增外貌档案", onClick = { creatingAppearance = true }, modifier = Modifier.weight(1f))
                        SecondaryOutlineButton("导入智绘姬配置", onClick = { showZhihuijiImport = true })
                    }
                    if (list.isEmpty()) {
                        Text("暂无角色外貌档案", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                    }
                    list.forEach { entry ->
                        EditorialCard(onClick = { editingAppearance = entry }, contentPadding = PaddingValues(14.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${entry.name}${if (entry.locked) " · 已锁定" else ""}",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (appearanceScope == 1) {
                                        Text(
                                            "提升为全局",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.secondary,
                                            modifier = Modifier.clickable {
                                                scope.launch {
                                                    val promoted = entry.copy(
                                                        id = "g-${UUID.randomUUID().toString().take(8)}",
                                                        scope = "global",
                                                        locked = true,
                                                    )
                                                    val next = globalAppearances.filterNot { it.name.equals(entry.name, true) } + promoted
                                                    container.imageGenRepository.saveGlobalAppearances(next)
                                                    onMessage("已提升为全局冻结档案", false)
                                                }
                                            },
                                        )
                                    }
                                    if (entry.history.isNotEmpty()) {
                                        Text(
                                            "历史 (${entry.history.size})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.secondary,
                                            modifier = Modifier.clickable { historyAppearance = entry },
                                        )
                                    }
                                }
                            }
                            val summary = listOf(entry.fandom, entry.sex, entry.hair, entry.eyes, entry.skin, entry.body, entry.outfit)
                                .filter(String::isNotBlank).joinToString(", ")
                            if (summary.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(summary, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                            }
                        }
                    }
                }
            }

            1 -> {
                // Artist presets
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("画师串 (${imageConfig.artistPresets.size})", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    SecondaryOutlineButton("新增画师串", onClick = { creatingArtist = true })
                }
                imageConfig.artistPresets.forEach { preset ->
                    EditorialCard(onClick = { editingArtist = preset }, contentPadding = PaddingValues(14.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(preset.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = palette.ink)
                            Icon(
                                StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary,
                                modifier = Modifier.size(16.dp).clickable {
                                    scope.launch {
                                        container.imageGenFacade.saveConfig(imageConfig.copy(artistPresets = imageConfig.artistPresets.filterNot { it.id == preset.id }))
                                    }
                                },
                            )
                        }
                        if (preset.positiveTags.isNotBlank()) {
                            Text(preset.positiveTags, style = MaterialTheme.typography.bodySmall, color = palette.secondary, maxLines = 2)
                        }
                    }
                }

                HairlineDivider()
                // NAI Vibe references with explicit encodeVibe action
                val activePlan = imageConfig.naiPlans.firstOrNull()
                val currentModel = activePlan?.model ?: "nai-diffusion-4-5-full"
                val currentModelKey = naiVibeModelKey(currentModel)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("NAI 风格参考图 (${imageConfig.vibes.size})", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        Text("当前模型：$currentModel ($currentModelKey)", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                    }
                    SecondaryOutlineButton("添加 Vibe", onClick = { pickTarget = "vibe"; refImageLauncher.launch(arrayOf("image/*")) })
                }
                imageConfig.vibes.forEach { vibe ->
                    val encoded = vibe.encodedByModel.containsKey(currentModelKey)
                    EditorialCard(contentPadding = PaddingValues(12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val bmp = rememberDecodedMediaBitmap(container, vibe.mediaId)
                            if (bmp != null) {
                                Image(bmp, vibe.name, contentScale = ContentScale.Crop, modifier = Modifier.size(52.dp).clip(StminiShapes.Small))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(vibe.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                Text(
                                    if (encoded) "已编码：$currentModelKey · 全部=${vibe.encodedByModel.keys.joinToString(",")}"
                                    else "未针对 $currentModelKey 编码",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (encoded) palette.success else palette.clay,
                                )
                            }
                            SecondaryOutlineButton("编码", onClick = {
                                scope.launch {
                                    val ep = imageConfig.naiEndpoints.firstOrNull { it.id == activePlan?.endpointId }
                                        ?: imageConfig.naiEndpoints.firstOrNull()
                                    if (ep == null) { onMessage("请先在设置中配置 NovelAI 接入点", true); return@launch }
                                    val bytes = (container.mediaAttachmentStore.get(vibe.mediaId) as? DomainResult.Ok)?.value
                                    if (bytes == null) { onMessage("找不到 Vibe 图片数据", true); return@launch }
                                    when (val res = container.imageGenClient.encodeVibe(ep, currentModel, bytes)) {
                                        is DomainResult.Err -> onMessage(res.error.message, true)
                                        is DomainResult.Ok -> {
                                            val updated = vibe.copy(encodedByModel = vibe.encodedByModel + (currentModelKey to res.value))
                                            container.imageGenFacade.saveConfig(imageConfig.copy(vibes = imageConfig.vibes.map { if (it.id == vibe.id) updated else it }))
                                            onMessage("Vibe 已按 $currentModelKey 编码并保存", false)
                                        }
                                    }
                                }
                            })
                            Icon(
                                StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary,
                                modifier = Modifier.size(16.dp).clickable {
                                    scope.launch {
                                        container.imageGenFacade.saveConfig(imageConfig.copy(vibes = imageConfig.vibes.filterNot { it.id == vibe.id }))
                                    }
                                },
                            )
                        }
                    }
                }

                HairlineDivider()
                // NAI Precise references
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("NAI 精准参考图 (${imageConfig.preciseReferences.size})", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    SecondaryOutlineButton("添加参考图", onClick = { pickTarget = "precise"; refImageLauncher.launch(arrayOf("image/*")) })
                }
                imageConfig.preciseReferences.forEach { ref ->
                    EditorialCard(contentPadding = PaddingValues(12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val bmp = rememberDecodedMediaBitmap(container, ref.mediaId)
                            if (bmp != null) {
                                Image(bmp, ref.name, contentScale = ContentScale.Crop, modifier = Modifier.size(52.dp).clip(StminiShapes.Small))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(ref.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                                SunkenSegmentedBar(
                                    items = PreciseReferenceType.entries.map { it.name },
                                    selectedIndex = ref.type.ordinal,
                                    onSelect = { idx ->
                                        scope.launch {
                                            val updated = ref.copy(type = PreciseReferenceType.entries[idx])
                                            container.imageGenFacade.saveConfig(imageConfig.copy(preciseReferences = imageConfig.preciseReferences.map { if (it.id == ref.id) updated else it }))
                                        }
                                    },
                                )
                                Text("强度 ${"%.2f".format(ref.strength)} · 保真 ${"%.2f".format(ref.fidelity)}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            }
                            Icon(
                                StminiIcons.Trash, contentDescription = "删除", tint = palette.tertiary,
                                modifier = Modifier.size(16.dp).clickable {
                                    scope.launch {
                                        container.imageGenFacade.saveConfig(imageConfig.copy(preciseReferences = imageConfig.preciseReferences.filterNot { it.id == ref.id }))
                                    }
                                },
                            )
                        }
                    }
                }
            }

            2 -> {
                activeSession?.summary?.id?.let { activeChatId ->
                    MissingGalleryMediaCard(container = container, chatId = activeChatId, onMessage = onMessage)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("智绘姬预设与外貌导入", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
                    SecondaryOutlineButton("导入智绘姬配置", onClick = { showZhihuijiImport = true })
                }
                val allImages = floorImagesMap.values.flatten().sortedByDescending { it.createdAtEpochMs }
                Text("全部楼层配图 (${allImages.size})", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
                if (allImages.isEmpty()) {
                    Text("还没有生成过楼层配图", style = MaterialTheme.typography.bodySmall, color = palette.tertiary)
                }
                allImages.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { rec ->
                            val bmp = rememberDecodedMediaBitmap(container, rec.mediaId)
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(StminiShapes.Medium)
                                    .background(palette.surface)
                                    .border(1.dp, palette.hairline, StminiShapes.Medium)
                                    .clickable { lightboxRecord = rec },
                            ) {
                                if (bmp != null) {
                                    Image(bmp, rec.prompt, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxWidth().height(150.dp))
                                } else {
                                    Box(Modifier.fillMaxWidth().height(150.dp).background(palette.surfaceSunk), contentAlignment = Alignment.Center) {
                                        Text(rec.status.labelZh(), style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                    }
                                }
                                Text(
                                    rec.prompt.take(30).ifBlank { rec.id },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.secondary,
                                    maxLines = 1,
                                    modifier = Modifier.padding(8.dp),
                                )
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    // Appearance create/edit dialog
    if (creatingAppearance || editingAppearance != null) {
        val existing = editingAppearance
        var name by remember(existing) { mutableStateOf(existing?.name.orEmpty()) }
        var fandom by remember(existing) { mutableStateOf(existing?.fandom.orEmpty()) }
        var sex by remember(existing) { mutableStateOf(existing?.sex.orEmpty()) }
        var hair by remember(existing) { mutableStateOf(existing?.hair.orEmpty()) }
        var eyes by remember(existing) { mutableStateOf(existing?.eyes.orEmpty()) }
        var skin by remember(existing) { mutableStateOf(existing?.skin.orEmpty()) }
        var body by remember(existing) { mutableStateOf(existing?.body.orEmpty()) }
        var extra by remember(existing) { mutableStateOf(existing?.extra.orEmpty()) }
        var outfit by remember(existing) { mutableStateOf(existing?.outfit.orEmpty()) }
        var raw by remember(existing) { mutableStateOf(existing?.raw.orEmpty()) }
        var nl by remember(existing) { mutableStateOf(existing?.nl.orEmpty()) }
        var locked by remember(existing) { mutableStateOf(existing?.locked ?: (appearanceScope == 0)) }
        AlertDialog(
            onDismissRequest = { creatingAppearance = false; editingAppearance = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增外貌档案" else "编辑外貌档案", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "角色名")
                    EditorialTextField(fandom, { fandom = it }, label = "所属作品")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(sex, { sex = it }, label = "性别", modifier = Modifier.weight(1f))
                        EditorialTextField(skin, { skin = it }, label = "肤色", modifier = Modifier.weight(1f))
                    }
                    EditorialTextField(hair, { hair = it }, label = "发型发色")
                    EditorialTextField(eyes, { eyes = it }, label = "瞳色")
                    EditorialTextField(body, { body = it }, label = "体型")
                    EditorialTextField(outfit, { outfit = it }, label = "服装")
                    EditorialTextField(extra, { extra = it }, label = "附加特征")
                    EditorialTextField(raw, { raw = it }, label = "完整标签覆盖", singleLine = false, minLines = 2, maxLines = 5)
                    EditorialTextField(nl, { nl = it }, label = "自然语言描述", singleLine = false, minLines = 2, maxLines = 5)
                    EditorialSwitchRow("锁定（禁止 AI 修改）", locked, { locked = it })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isBlank()) return@TextButton
                    scope.launch {
                        val before = existing?.let { mapOf("fandom" to it.fandom, "sex" to it.sex, "hair" to it.hair, "eyes" to it.eyes, "skin" to it.skin, "body" to it.body, "extra" to it.extra, "outfit" to it.outfit, "raw" to it.raw, "nl" to it.nl) }.orEmpty()
                        val after = mapOf("fandom" to fandom, "sex" to sex, "hair" to hair, "eyes" to eyes, "skin" to skin, "body" to body, "extra" to extra, "outfit" to outfit, "raw" to raw, "nl" to nl)
                        val history = (existing?.history.orEmpty() + CharAppearanceChange(System.currentTimeMillis(), if (existing == null) "new" else "manual", before, after)).takeLast(50)
                        val updated = CharAppearanceEntry(
                            id = existing?.id ?: "app-${UUID.randomUUID().toString().take(8)}",
                            name = name.trim(),
                            scope = if (appearanceScope == 0) "global" else "chat:${activeSession?.summary?.id?.value.orEmpty()}",
                            fandom = fandom, sex = sex, hair = hair, eyes = eyes, skin = skin, body = body,
                            extra = extra, outfit = outfit, raw = raw, nl = nl,
                            source = AppearanceSource.MANUAL, locked = locked, history = history,
                        )
                        if (appearanceScope == 0) {
                            val next = if (existing == null) globalAppearances + updated else globalAppearances.map { if (it.id == existing.id) updated else it }
                            container.imageGenRepository.saveGlobalAppearances(next)
                        } else {
                            val chatId = activeSession?.summary?.id ?: return@launch
                            val next = if (existing == null) chatAppearances + updated else chatAppearances.map { if (it.id == existing.id) updated else it }
                            container.imageGenRepository.saveChatAppearances(chatId, next)
                            reloadChatAppearances()
                        }
                        creatingAppearance = false; editingAppearance = null
                        onMessage("外貌档案已保存", false)
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { creatingAppearance = false; editingAppearance = null }) { Text("取消", color = palette.secondary) }
            },
        )
    }

    // Appearance history rollback dialog
    historyAppearance?.let { entry ->
        AlertDialog(
            onDismissRequest = { historyAppearance = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text("${entry.name} · 变更历史", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    entry.history.forEachIndexed { idx, ch ->
                        EditorialCard(contentPadding = PaddingValues(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("#${idx + 1} · ${ch.reason}", style = MaterialTheme.typography.labelMedium, color = palette.ink)
                                SecondaryOutlineButton("回滚到此版之前", onClick = {
                                    scope.launch {
                                        if (appearanceScope == 0) {
                                            val b = ch.before
                                            val restored = entry.copy(
                                                fandom = b["fandom"] ?: entry.fandom, sex = b["sex"] ?: entry.sex,
                                                hair = b["hair"] ?: entry.hair, eyes = b["eyes"] ?: entry.eyes,
                                                skin = b["skin"] ?: entry.skin, body = b["body"] ?: entry.body,
                                                extra = b["extra"] ?: entry.extra, outfit = b["outfit"] ?: entry.outfit,
                                                raw = b["raw"] ?: entry.raw, nl = b["nl"] ?: entry.nl,
                                                history = (entry.history + CharAppearanceChange(System.currentTimeMillis(), "rollback", ch.after, b)).takeLast(50),
                                            )
                                            container.imageGenRepository.saveGlobalAppearances(globalAppearances.map { if (it.id == entry.id) restored else it })
                                        } else {
                                            val chatId = activeSession?.summary?.id ?: return@launch
                                            when (val r = container.imageGenFacade.rollbackAppearance(chatId, entry.id, idx)) {
                                                is DomainResult.Ok -> reloadChatAppearances()
                                                is DomainResult.Err -> { onMessage(r.error.message, true); return@launch }
                                            }
                                        }
                                        historyAppearance = null
                                        onMessage("已回滚外貌档案", false)
                                    }
                                })
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { historyAppearance = null }) { Text("关闭", color = palette.ink) } },
        )
    }

    // Artist preset dialog
    if (creatingArtist || editingArtist != null) {
        val existing = editingArtist
        var name by remember(existing) { mutableStateOf(existing?.name.orEmpty()) }
        var pos by remember(existing) { mutableStateOf(existing?.positiveTags.orEmpty()) }
        var qual by remember(existing) { mutableStateOf(existing?.qualityTags.orEmpty()) }
        var neg by remember(existing) { mutableStateOf(existing?.negativeTags.orEmpty()) }
        AlertDialog(
            onDismissRequest = { creatingArtist = false; editingArtist = null },
            containerColor = palette.surface,
            shape = StminiShapes.Large,
            title = { Text(if (existing == null) "新增画师串" else "编辑画师串", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(name, { name = it }, label = "名称")
                    EditorialTextField(pos, { pos = it }, label = "正面画师 Tags", singleLine = false, minLines = 2, maxLines = 5)
                    EditorialTextField(qual, { qual = it }, label = "质量词", singleLine = false, minLines = 2, maxLines = 4)
                    EditorialTextField(neg, { neg = it }, label = "负面词", singleLine = false, minLines = 2, maxLines = 4)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isBlank()) return@TextButton
                    scope.launch {
                        val updated = ArtistPreset(existing?.id ?: "artist-${UUID.randomUUID().toString().take(8)}", name.trim(), pos, qual, neg, existing?.previewMediaId)
                        val next = if (existing == null) imageConfig.artistPresets + updated else imageConfig.artistPresets.map { if (it.id == existing.id) updated else it }
                        container.imageGenFacade.saveConfig(imageConfig.copy(artistPresets = next))
                        creatingArtist = false; editingArtist = null
                        onMessage("画师串已保存", false)
                    }
                }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { creatingArtist = false; editingArtist = null }) { Text("取消", color = palette.secondary) } },
        )
    }

    if (showZhihuijiImport) {
        ZhihuijiImportDialog(
            container = container,
            imageConfig = imageConfig,
            globalAppearances = globalAppearances,
            onDismiss = { showZhihuijiImport = false },
            onMessage = onMessage,
        )
    }

    lightboxRecord?.let { rec ->
        ImageLightboxDialog(
            container = container,
            record = rec,
            onDismiss = { lightboxRecord = null },
            onSaveToSaf = { pendingSaveImage = it; saveImageLauncher.launch("stmini_${it.id}.png") },
            onRegenerate = { scope.launch { container.imageGenFacade.regenerate(it.id) } },
            onEditAndRegenerate = { r, p, nl -> scope.launch { container.imageGenFacade.editAndRegenerate(r.id, p, nl) } },
            onRewritePrompt = { scope.launch { container.imageGenFacade.rewritePrompt(it.id) } },
            onDeleteSingle = {
                scope.launch {
                    when (val r = container.imageGenFacade.deleteFloorImage(it.chatId, it.id)) {
                        is DomainResult.Ok -> onMessage("已删除单张配图", false)
                        is DomainResult.Err -> onMessage(r.error.message, true)
                    }
                }
            },
        )
    }
}


@Composable
private fun ZhihuijiImportDialog(
    container: StminiAppContainer,
    imageConfig: ImageGenConfig,
    globalAppearances: List<CharAppearanceEntry>,
    onDismiss: () -> Unit,
    onMessage: (String, Boolean) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var rawText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.decodeToString() }.getOrNull()
                }
                if (text != null) rawText = text else onMessage("读取智绘姬文件失败", true)
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("导入智绘姬配置", style = MaterialTheme.typography.titleLarge, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("粘贴或选择智绘姬导出的 JSON 文件。将导入角色外貌与画师串，不会修改或删除现有无关配置。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                SecondaryOutlineButton("从文件选择 JSON", onClick = { fileLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) })
                EditorialTextField(
                    value = rawText,
                    onValueChange = { rawText = it.take(4 * 1024 * 1024) },
                    label = "智绘姬 JSON 内容",
                    singleLine = false, minLines = 6, maxLines = 14,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = rawText.isNotBlank() && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.Default) {
                                com.stmini.core.engine.image.BaiBaiImageParityHelpers.importZhihuijiJson(rawText)
                            }
                            if (result.totalImported == 0 && result.positiveTemplates.isEmpty() && result.negativeTemplates.isEmpty()) {
                                onMessage(result.warnings.firstOrNull() ?: "未识别到可导入的外貌或画师配置", true)
                                return@launch
                            }
                            val existingNames = globalAppearances.map { it.name.lowercase() }.toSet()
                            val mergedApps = globalAppearances + result.appearances.filter { it.name.lowercase() !in existingNames }
                            val appSaved = container.imageGenRepository.saveGlobalAppearances(mergedApps)
                            if (appSaved is DomainResult.Err) {
                                onMessage(appSaved.error.message, true)
                                return@launch
                            }
                            val existingArtistIds = imageConfig.artistPresets.map { it.id }.toSet()
                            val newArtists = result.artistPresets.filter { it.id !in existingArtistIds }
                            val mergedTemplates = (result.positiveTemplates.take(5)).joinToString(", ")
                            val finalArtists = if (result.positiveTemplates.isNotEmpty()) {
                                newArtists + ArtistPreset(
                                    id = "artist-zhi-template-${UUID.randomUUID().toString().take(6)}",
                                    name = "智绘姬正面词模板 (${result.positiveTemplates.size})",
                                    positiveTags = mergedTemplates,
                                    negativeTags = result.negativeTemplates.take(5).joinToString(", "),
                                )
                            } else newArtists
                            val cfgSaved = container.imageGenFacade.saveConfig(imageConfig.copy(artistPresets = imageConfig.artistPresets + finalArtists))
                            if (cfgSaved is DomainResult.Err) {
                                onMessage(cfgSaved.error.message, true)
                            } else {
                                onMessage("智绘姬导入完成：外貌 +${mergedApps.size - globalAppearances.size}，画师 +${finalArtists.size}", false)
                                onDismiss()
                            }
                        } finally { busy = false }
                    }
                },
            ) { Text(if (busy) "导入中…" else "确认导入", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消", color = palette.secondary) } },
    )
}

@Composable
private fun MissingGalleryMediaCard(
    container: StminiAppContainer,
    chatId: ChatId,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var report by remember(chatId) { mutableStateOf<MissingImageMediaReport?>(null) }
    var scanning by remember(chatId) { mutableStateOf(false) }
    LaunchedEffect(chatId) {
        (container.imageGenFacade.scanMissingMedia(chatId) as? DomainResult.Ok)?.value?.let { report = it }
    }
    EditorialCard(contentPadding = PaddingValues(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("当前会话配图文件体检", style = MaterialTheme.typography.titleSmall, color = StminiThemeTokens.palette.ink)
                Text(
                    when {
                        scanning -> "正在扫描…"
                        report?.hasMissing == true -> "发现 ${report?.missingCount} 张配图本地文件缺失"
                        report != null -> "已检查 ${report?.checkedCount ?: 0} 条记录，无缺失文件"
                        else -> "尚未扫描"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (report?.hasMissing == true) StminiThemeTokens.palette.clay else StminiThemeTokens.palette.secondary,
                )
            }
            SecondaryOutlineButton("重新扫描", onClick = {
                scanning = true
                scope.launch {
                    try {
                        (container.imageGenFacade.scanMissingMedia(chatId) as? DomainResult.Ok)?.value?.let { report = it }
                    } finally { scanning = false }
                }
            })
        }
        val missing = report?.missingRecords.orEmpty()
        if (missing.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            SecondaryOutlineButton(
                if (scanning) "重绘中…" else "一键重绘缺失图片 (${missing.size})",
                onClick = {
                    scanning = true
                    scope.launch {
                        try {
                            var okCount = 0
                            missing.forEach { rec ->
                                if (container.imageGenFacade.regenerate(rec.id) is DomainResult.Ok) okCount++
                            }
                            (container.imageGenFacade.scanMissingMedia(chatId) as? DomainResult.Ok)?.value?.let { report = it }
                            onMessage("缺失配图重绘完成：$okCount/${missing.size}", okCount == 0)
                        } finally { scanning = false }
                    }
                },
            )
        }
    }
}

