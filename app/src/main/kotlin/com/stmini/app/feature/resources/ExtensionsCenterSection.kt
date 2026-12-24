package com.stmini.app.feature.resources

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private val extPrettyJson = Json { prettyPrint = true }

@Composable
internal fun ExtensionsCenterSection(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val activeSession by container.chatFacade.activeSession.collectAsState()
    val characters by container.characterFacade.characters.collectAsState()
    val hostStatus by container.webViewHostCoordinator.status.collectAsState()
    val activePresetId by container.resourceFacade.activePresetId.collectAsState()

    var subTab by remember { mutableStateOf(0) } // 0 = Variables, 1 = Scripts, 2 = STscript & Host

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SunkenSegmentedBar(
            items = listOf("变量树管理器", "酒馆助手脚本树", "STscript 与宿主"),
            selectedIndex = subTab,
            onSelect = { subTab = it },
        )

        when (subTab) {
            0 -> {
                val allKinds = listOf(
                    VariableScopeKind.GLOBAL, VariableScopeKind.CHARACTER, VariableScopeKind.CHAT,
                    VariableScopeKind.MESSAGE, VariableScopeKind.PRESET, VariableScopeKind.EXTENSION,
                )
                var selectedKindIdx by remember { mutableStateOf(0) }
                var targetIdText by remember { mutableStateOf("") }
                var msgIdText by remember { mutableStateOf("") }
                var swipeIdText by remember { mutableStateOf("0") }
                var jsonText by remember { mutableStateOf("{}") }
                var loadedEpoch by remember { mutableStateOf(0L) }
                var loadedRevision by remember { mutableStateOf(0L) }
                var statusNote by remember { mutableStateOf("") }

                val kind = allKinds[selectedKindIdx]
                fun buildKey(): ScopeKey? = when (kind) {
                    VariableScopeKind.GLOBAL -> ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "global")
                    VariableScopeKind.CHARACTER -> (targetIdText.ifBlank { activeSession?.summary?.characterId?.value.orEmpty() })
                        .takeIf(String::isNotBlank)?.let { ScopeKey.of(VariableScopeKind.CHARACTER, characterId = CharacterId(it)) }
                    VariableScopeKind.CHAT -> (targetIdText.ifBlank { activeSession?.summary?.id?.value.orEmpty() })
                        .takeIf(String::isNotBlank)?.let { ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId(it)) }
                    VariableScopeKind.MESSAGE -> {
                        val cId = targetIdText.ifBlank { activeSession?.summary?.id?.value.orEmpty() }
                        val mId = msgIdText.ifBlank { activeSession?.messages?.lastOrNull()?.id?.value.orEmpty() }
                        if (cId.isNotBlank() && mId.isNotBlank()) ScopeKey.of(
                            VariableScopeKind.MESSAGE, chatId = ChatId(cId), messageId = MessageId(mId), swipeId = swipeIdText.ifBlank { "0" },
                        ) else null
                    }
                    VariableScopeKind.PRESET -> (targetIdText.ifBlank { activePresetId?.value.orEmpty() })
                        .takeIf(String::isNotBlank)?.let { ScopeKey.of(VariableScopeKind.PRESET, presetId = PresetId(it)) }
                    VariableScopeKind.EXTENSION -> ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = targetIdText.ifBlank { "default" })
                    else -> null
                }

                SunkenSegmentedBar(
                    items = allKinds.map { it.name },
                    selectedIndex = selectedKindIdx,
                    onSelect = { selectedKindIdx = it },
                )
                if (kind != VariableScopeKind.GLOBAL) {
                    EditorialTextField(
                        targetIdText, { targetIdText = it },
                        label = when (kind) {
                            VariableScopeKind.CHARACTER -> "characterId（留空取当前会话角色）"
                            VariableScopeKind.CHAT, VariableScopeKind.MESSAGE -> "chatId（留空取当前会话）"
                            VariableScopeKind.PRESET -> "presetId（留空取当前激活预设）"
                            else -> "extensionId（默认 default）"
                        },
                    )
                }
                if (kind == VariableScopeKind.MESSAGE) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EditorialTextField(msgIdText, { msgIdText = it }, label = "messageId（留空取最新）", modifier = Modifier.weight(2f))
                        EditorialTextField(swipeIdText, { swipeIdText = it }, label = "swipeId", modifier = Modifier.weight(1f))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton("读取", onClick = {
                        scope.launch {
                            val key = buildKey() ?: run { onMessage("缺少目标作用域 ID", true); return@launch }
                            val epoch = container.scopedVariableRepository.activeEpochFor(key)
                            when (val r = container.scopedVariableRepository.read(key, epoch)) {
                                is DomainResult.Err -> onMessage(r.error.message, true)
                                is DomainResult.Ok -> {
                                    loadedEpoch = r.value.scopeEpoch
                                    loadedRevision = r.value.revision
                                    jsonText = runCatching { extPrettyJson.encodeToString(JsonElement.serializer(), r.value.data.root) }
                                        .getOrDefault(r.value.data.root.toString())
                                    statusNote = "rev=$loadedRevision · epoch=$loadedEpoch"
                                }
                            }
                        }
                    })
                    PrimaryCtaButton("保存变量", onClick = {
                        scope.launch {
                            val key = buildKey() ?: run { onMessage("缺少目标作用域 ID", true); return@launch }
                            val parsed = runCatching { RawJsonDocument.fromJsonString(jsonText) }.getOrElse {
                                onMessage("JSON 无效：${it.message}", true); return@launch
                            }
                            val epoch = if (loadedEpoch > 0L) loadedEpoch else container.scopedVariableRepository.activeEpochFor(key)
                            when (val w = container.scopedVariableRepository.write(key, epoch, loadedRevision, parsed)) {
                                is DomainResult.Err -> onMessage(w.error.message, true)
                                is DomainResult.Ok -> when (val commit = w.value) {
                                    is VariableCommitResult.Committed -> {
                                        loadedRevision = commit.snapshot.revision
                                        loadedEpoch = commit.snapshot.scopeEpoch
                                        statusNote = "已保存 rev=$loadedRevision"
                                        onMessage("变量已保存（rev=$loadedRevision）", false)
                                    }
                                    is VariableCommitResult.Conflict -> {
                                        loadedRevision = commit.current.revision
                                        statusNote = "并发冲突 rev=${commit.current.revision}"
                                        onMessage("并发冲突：请重新读取最新 rev=${commit.current.revision}", true)
                                    }
                                    is VariableCommitResult.ExpiredEpoch -> {
                                        statusNote = "Epoch 过期 (${commit.currentEpoch})"
                                        onMessage("作用域 Epoch 已过期，请重新读取", true)
                                    }
                                }
                            }
                        }
                    })
                }
                if (statusNote.isNotBlank()) Text(statusNote, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                EditorialTextField(jsonText, { jsonText = it }, label = "JSON 内容", singleLine = false, minLines = 8, maxLines = 18)
            }

            1 -> {
                // Modern tavern_helper script tree (revisioned)
                var docRevision by remember { mutableStateOf(0L) }
                var modernTreesText by remember { mutableStateOf("[]") }
                var legacyReadOnly by remember { mutableStateOf("（空）") }
                var selectedCharIdx by remember { mutableStateOf(0) }
                var cardModernText by remember { mutableStateOf("[]") }

                suspend fun loadModernAndLegacy() {
                    when (val snap = container.scriptTreeRepository.readDocumentWithRevision()) {
                        is DomainResult.Ok -> {
                            docRevision = snap.value.revision
                            val arr = (snap.value.document.root as? JsonObject)?.get("scripts") as? JsonArray ?: JsonArray(emptyList())
                            modernTreesText = runCatching { extPrettyJson.encodeToString(JsonElement.serializer(), arr) }.getOrDefault(arr.toString())
                        }
                        is DomainResult.Err -> onMessage(snap.error.message, true)
                    }
                    when (val leg = container.scriptTreeRepository.readLegacy()) {
                        is DomainResult.Ok -> legacyReadOnly = if (leg.value.isEmpty()) "（无旧 th_scripts）" else leg.value.joinToString("\n---\n") {
                            "${it.name ?: "legacy"}: ${it.script.take(200)}"
                        }
                        is DomainResult.Err -> legacyReadOnly = leg.error.message
                    }
                }
                LaunchedEffect(Unit) { loadModernAndLegacy() }

                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    Text("现代脚本树（tavern_helper · rev=$docRevision）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(modernTreesText, { modernTreesText = it }, label = "scripts JSON 数组", singleLine = false, minLines = 6, maxLines = 14)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryOutlineButton("刷新", onClick = { scope.launch { loadModernAndLegacy() } })
                        PrimaryCtaButton("保存脚本树", onClick = {
                            scope.launch {
                                val arr = runCatching { Json.parseToJsonElement(modernTreesText) as? JsonArray }.getOrNull()
                                if (arr == null) { onMessage("必须是 JSON 数组", true); return@launch }
                                when (val w = container.scriptTreeRepository.replaceTrees(arr.map(RawJsonDocument::of), docRevision)) {
                                    is DomainResult.Err -> onMessage(w.error.message, true)
                                    is DomainResult.Ok -> when (val c = w.value) {
                                        is VariableCommitResult.Committed -> {
                                            docRevision = c.snapshot.revision
                                            onMessage("脚本树已保存（rev=$docRevision）", false)
                                        }
                                        is VariableCommitResult.Conflict -> onMessage("并发冲突，请刷新后重试", true)
                                        is VariableCommitResult.ExpiredEpoch -> onMessage("Epoch 过期", true)
                                    }
                                }
                            }
                        })
                    }
                }

                EditorialCard(contentPadding = PaddingValues(14.dp), backgroundColor = palette.surfaceSunk) {
                    Text("旧 th_scripts（只读独立展示，不混入现代树）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Spacer(Modifier.height(4.dp))
                    Text(legacyReadOnly, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                }

                if (characters.isNotEmpty()) {
                    EditorialCard(contentPadding = PaddingValues(14.dp)) {
                        Text("角色卡自带脚本（readCard / writeCard）", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                        Spacer(Modifier.height(6.dp))
                        SunkenSegmentedBar(
                            items = characters.map { it.name },
                            selectedIndex = selectedCharIdx.coerceIn(0, characters.lastIndex),
                            onSelect = { selectedCharIdx = it },
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton("读取角色脚本", onClick = {
                                val ch = characters.getOrNull(selectedCharIdx) ?: return@SecondaryOutlineButton
                                scope.launch {
                                    val detail = (container.characterFacade.getCharacter(ch.id) as? DomainResult.Ok)?.value ?: return@launch
                                    val snap = container.scriptTreeRepository.readCard(detail.rawDocument)
                                    val arr = JsonArray(snap.trees.map { it.root })
                                    cardModernText = runCatching { extPrettyJson.encodeToString(JsonElement.serializer(), arr) }.getOrDefault(arr.toString())
                                    onMessage("已读取 ${snap.trees.size} 个现代树 · ${snap.legacy.size} 个旧脚本", false)
                                }
                            })
                            SecondaryOutlineButton("回写角色卡", onClick = {
                                val ch = characters.getOrNull(selectedCharIdx) ?: return@SecondaryOutlineButton
                                scope.launch {
                                    val arr = runCatching { Json.parseToJsonElement(cardModernText) as? JsonArray }.getOrNull()
                                    if (arr == null) { onMessage("必须是 JSON 数组", true); return@launch }
                                    val detail = (container.characterFacade.getCharacter(ch.id) as? DomainResult.Ok)?.value ?: return@launch
                                    val nextDoc = container.scriptTreeRepository.writeCard(detail.rawDocument, modernTrees = arr.map(RawJsonDocument::of))
                                    val extPath = if ((detail.rawDocument.root as? JsonObject)?.containsKey("data") == true) {
                                        listOf("data", "extensions", "tavern_helper")
                                    } else listOf("extensions", "tavern_helper")
                                    val nextTh = JsonPatchHelper.getAt(nextDoc, extPath)
                                    val patch = JsonPatchHelper.buildPatch(detail.rawDocument, detail.summary.revision, listOf(extPath to nextTh))
                                    if (patch != null) {
                                        when (val r = container.characterFacade.patchCharacter(ch.id, patch)) {
                                            is DomainResult.Ok -> onMessage("已写回角色卡脚本", false)
                                            is DomainResult.Err -> onMessage(r.error.message, true)
                                        }
                                    } else onMessage("无改动", false)
                                }
                            })
                        }
                        Spacer(Modifier.height(6.dp))
                        EditorialTextField(cardModernText, { cardModernText = it }, label = "tavern_helper.scripts", singleLine = false, minLines = 4, maxLines = 10)
                    }
                }
            }

            2 -> {
                var scriptInput by remember { mutableStateOf("") }
                var scriptOutput by remember { mutableStateOf("") }
                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    Text("STscript 调试台", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(scriptInput, { scriptInput = it }, label = "输入 STscript（不含或含前导 / 均可）", placeholder = "/echo hello", singleLine = false, minLines = 2, maxLines = 6)
                    Spacer(Modifier.height(8.dp))
                    PrimaryCtaButton("执行", onClick = {
                        scope.launch {
                            val src = scriptInput.trim().removePrefix("/")
                            when (val r = container.stscriptExecutor.execute(src)) {
                                is DomainResult.Ok -> { scriptOutput = r.value.output ?: "(无输出)"; onMessage("执行完成", false) }
                                is DomainResult.Err -> { scriptOutput = "错误：${r.error.message}"; onMessage(r.error.message, true) }
                            }
                        }
                    })
                    if (scriptOutput.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(scriptOutput, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = palette.secondary)
                    }
                }
                EditorialCard(contentPadding = PaddingValues(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("WebView 卡片宿主", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                            Text("状态：${hostStatus.state} · generation=${hostStatus.generation}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                        SecondaryOutlineButton("重建宿主", onClick = {
                            scope.launch {
                                container.webViewHostCoordinator.requestRebuild("extensions_manual_rebuild")
                                onMessage("已触发宿主重建", false)
                            }
                        })
                    }
                }
            }
        }
    }
}
