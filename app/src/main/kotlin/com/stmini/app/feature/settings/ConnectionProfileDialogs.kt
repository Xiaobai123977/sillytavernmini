package com.stmini.app.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.HairlineDivider
import com.stmini.app.ui.PrimaryCtaButton
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.SunkenChip
import com.stmini.core.engine.facade.ConnectionProfileService
import com.stmini.core.engine.preset.ModernDefaultPresetCatalog
import com.stmini.core.engine.preset.ModernDefaultPresetSeed
import com.stmini.core.model.ConnectionProfile
import com.stmini.core.model.DomainResult
import kotlinx.coroutines.launch

/**
 * 连接档案管理对话框：列出已存档案（含激活徽标）、一键切换/删除，「保存当前配置为档案」编辑表单。
 * 暖象牙中文编辑风，跟随设置页主题令牌。
 */
@Composable
fun ConnectionProfileManagerDialog(
    service: ConnectionProfileService,
    onDismiss: () -> Unit,
    onNotify: (String, Boolean) -> Unit = { _, _ -> },
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    var profiles by remember { mutableStateOf<List<ConnectionProfile>>(emptyList()) }
    var activeId by remember { mutableStateOf<String?>(null) }
    var showSaveForm by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<ConnectionProfile?>(null) }

    suspend fun refresh() {
        profiles = service.listProfiles()
        activeId = service.activeProfile()?.id
    }

    LaunchedEffect(Unit) { service.restore(); refresh() }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("连接档案", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (profiles.isEmpty()) {
                    Text(
                        "还没有连接档案。调整好 AI 连接后，用下方按钮把当前配置保存为一份可一键切换的档案。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.secondary,
                    )
                } else {
                    profiles.forEach { profile ->
                        val isActive = profile.id == activeId
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(StminiShapes.Small)
                                .background(if (isActive) palette.canvas else palette.surface)
                                .clickable {
                                    scope.launch {
                                        when (val r = service.applyProfile(profile.id) { DomainResult.Ok(Unit) }) {
                                            is DomainResult.Ok -> { onNotify("已切换到「${r.value.name}」", false); refresh() }
                                            is DomainResult.Err -> onNotify(r.error.message, true)
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (isActive) {
                                    Box(Modifier.size(7.dp).clip(CircleShape).background(palette.success))
                                    Text("当前", style = MaterialTheme.typography.labelSmall, color = palette.success)
                                }
                                Text(
                                    profile.name,
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = {
                                    scope.launch {
                                        when (val r = service.applyProfile(profile.id) { DomainResult.Ok(Unit) }) {
                                            is DomainResult.Ok -> { onNotify("已切换到「${r.value.name}」", false); refresh() }
                                            is DomainResult.Err -> onNotify(r.error.message, true)
                                        }
                                    }
                                }) { Text("切换", color = palette.clay) }
                                TextButton(onClick = { editingProfile = profile }) { Text("编辑", color = palette.secondary) }
                                TextButton(onClick = {
                                    scope.launch {
                                        when (val r = service.deleteProfile(profile.id)) {
                                            is DomainResult.Ok -> { onNotify("已删除「${profile.name}」", false); refresh() }
                                            is DomainResult.Err -> onNotify(r.error.message, true)
                                        }
                                    }
                                }) { Text("删除", color = palette.danger) }
                            }
                            if (profile.description.isNotBlank()) {
                                Text(profile.description, style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            val bindings = listOfNotNull(
                                profile.presetId?.let { "预设 $it" },
                                profile.modelId?.let { "模型 $it" },
                                profile.reasoningTemplateId?.let { "思考 $it" },
                            ).joinToString(" · ")
                            if (bindings.isNotBlank()) {
                                Text(bindings, style = MaterialTheme.typography.labelSmall, color = palette.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        HairlineDivider()
                    }
                }
                Spacer(Modifier.height(4.dp))
                SecondaryOutlineButton("保存当前配置为档案", onClick = { showSaveForm = true }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
    )

    if (showSaveForm) {
        ConnectionProfileEditorDialog(
            existing = null,
            service = service,
            onDismiss = { showSaveForm = false },
            onSaved = { showSaveForm = false; onNotify("连接档案已保存", false) },
            onError = { onNotify(it, true) },
        )
    }
    editingProfile?.let { editing ->
        ConnectionProfileEditorDialog(
            existing = editing,
            service = service,
            onDismiss = { editingProfile = null },
            onSaved = { editingProfile = null; onNotify("连接档案已更新", false) },
            onError = { onNotify(it, true) },
        )
    }
}

/** 档案编辑表单：名称、描述、绑定预设/思考模板与温度/最大输出覆盖。 */
@Composable
fun ConnectionProfileEditorDialog(
    existing: ConnectionProfile?,
    service: ConnectionProfileService,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onError: (String) -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    var name by remember(existing) { mutableStateOf(existing?.name.orEmpty()) }
    var description by remember(existing) { mutableStateOf(existing?.description.orEmpty()) }
    var presetBinding by remember(existing) { mutableStateOf(existing?.presetId.orEmpty()) }
    var reasoningBinding by remember(existing) { mutableStateOf(existing?.reasoningTemplateId.orEmpty()) }
    var tempText by remember(existing) { mutableStateOf(existing?.temperature?.toString().orEmpty()) }
    var maxTokensText by remember(existing) { mutableStateOf(existing?.maxOutputTokens?.toString().orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = {
            Text(
                if (existing == null) "保存当前配置为档案" else "编辑连接档案",
                style = MaterialTheme.typography.headlineSmall,
                color = palette.ink,
            )
        },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                EditorialTextField(name, { name = it }, label = "档案名称", placeholder = "例如：夜色长写")
                EditorialTextField(description, { description = it }, label = "描述（可选）", placeholder = "这份配置的用途")
                EditorialTextField(presetBinding, { presetBinding = it }, label = "绑定预设 ID（可选，留空不切换）")
                EditorialTextField(reasoningBinding, { reasoningBinding = it }, label = "思考模板名（可选）", placeholder = "例如：DeepSeek R1")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorialTextField(tempText, { tempText = it }, label = "温度覆盖（可选）", modifier = Modifier.weight(1f))
                    EditorialTextField(maxTokensText, { maxTokensText = it }, label = "最大输出覆盖（可选）", modifier = Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    val profile = (existing ?: ConnectionProfile(id = "", name = name)).copy(
                        name = name,
                        description = description,
                        presetId = presetBinding.trim().takeIf { it.isNotEmpty() },
                        reasoningTemplateId = reasoningBinding.trim().takeIf { it.isNotEmpty() },
                        temperature = tempText.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull(),
                        maxOutputTokens = maxTokensText.trim().takeIf { it.isNotEmpty() }?.toIntOrNull(),
                    )
                    when (val r = service.saveProfile(profile)) {
                        is DomainResult.Ok -> onSaved()
                        is DomainResult.Err -> onError(r.error.message)
                    }
                }
            }) { Text("保存", color = palette.ink, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = palette.secondary) }
        },
    )
}

/** 现代默认预设浏览对话框：展示 4 个精选种子，一键导入所选或一键补全全部。 */
@Composable
fun ModernDefaultPresetsDialog(
    importSeed: suspend (ModernDefaultPresetSeed) -> DomainResult<Unit>,
    seedAllMissing: suspend () -> DomainResult<Int>,
    onDismiss: () -> Unit,
    onNotify: (String, Boolean) -> Unit = { _, _ -> },
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val seeds = remember { ModernDefaultPresetCatalog.seeds }
    var selectedKeys by remember { mutableStateOf(setOf<String>()) }
    var importing by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!importing) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("现代默认预设", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "精选的现代 Chat Completion 预设种子。导入只新增、不覆盖同名预设。",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
                seeds.forEach { seed ->
                    val selected = seed.key in selectedKeys
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Small)
                            .background(if (selected) palette.canvas else palette.surface)
                            .clickable {
                                selectedKeys = if (selected) selectedKeys - seed.key else selectedKeys + seed.key
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            Modifier
                                .padding(top = 5.dp)
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(if (selected) palette.success else palette.tertiary),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(seed.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = palette.ink)
                            Text(seed.description, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            Text("思考模板：${seed.reasoningTemplateId}", style = MaterialTheme.typography.labelSmall, color = palette.clay)
                        }
                    }
                    HairlineDivider()
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton(
                        text = if (importing) "导入中…" else "导入所选（${selectedKeys.size}）",
                        enabled = !importing && selectedKeys.isNotEmpty(),
                        onClick = {
                            importing = true
                            scope.launch {
                                var okCount = 0
                                seeds.filter { it.key in selectedKeys }.forEach { seed ->
                                    when (importSeed(seed)) { is DomainResult.Ok -> okCount++; is DomainResult.Err -> Unit }
                                }
                                importing = false
                                onNotify("已导入 $okCount 个预设", false)
                                onDismiss()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryCtaButton(
                        text = if (importing) "补全中…" else "一键补全全部默认预设",
                        enabled = !importing,
                        onClick = {
                            importing = true
                            scope.launch {
                                when (val r = seedAllMissing()) {
                                    is DomainResult.Ok -> { onNotify("补全完成，共导入 ${r.value} 个预设", false); onDismiss() }
                                    is DomainResult.Err -> { onNotify(r.error.message, true); importing = false }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (!importing) onDismiss() }) { Text("关闭", color = palette.secondary) }
        },
    )
}
