package com.stmini.app.feature.characters

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

@Composable
fun GroupEditorScreen(
    container: StminiAppContainer,
    groupId: GroupId,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val allCharacters by container.characterFacade.characters.collectAsState()

    var detail by remember(groupId) { mutableStateOf<GroupDetail?>(null) }
    var name by remember { mutableStateOf("") }
    var strategy by remember { mutableStateOf(GroupActivationStrategy.NATURAL) }
    var allowSelfResponses by remember { mutableStateOf(false) }
    val orderedMembers = remember { mutableStateListOf<CharacterId>() }
    val disabledMembers = remember { mutableStateListOf<CharacterId>() }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    fun applyLoaded(g: GroupDetail) {
        detail = g
        name = g.summary.name
        strategy = g.summary.activationStrategy
        allowSelfResponses = g.allowSelfResponses
        orderedMembers.clear()
        orderedMembers.addAll(g.summary.memberIds)
        disabledMembers.clear()
        disabledMembers.addAll(g.disabledMemberIds)
    }

    LaunchedEffect(groupId) {
        when (val r = container.groupFacade.getGroup(groupId)) {
            is DomainResult.Ok -> applyLoaded(r.value)
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
        }
    }

    fun saveGroup() {
        val current = detail ?: return
        if (name.isBlank()) { statusText = "群聊名称不能为空"; statusError = true; return }
        if (orderedMembers.isEmpty()) { statusText = "至少保留一名成员"; statusError = true; return }
        scope.launch {
            // Strictly write real repository keys: name, activationStrategy (enum name), allowSelfResponses (boolean)
            val patch = JsonPatchHelper.buildPatch(
                current.rawDocument,
                current.summary.revision,
                listOf(
                    listOf("name") to JsonPrimitive(name.trim()),
                    listOf("activationStrategy") to JsonPrimitive(strategy.name),
                    listOf("allowSelfResponses") to JsonPrimitive(allowSelfResponses),
                ),
            )
            var latestRevision = current.summary.revision
            if (patch != null) {
                when (val patched = container.groupFacade.patchGroup(groupId, patch)) {
                    is DomainResult.Err -> {
                        statusText = patched.error.message
                        statusError = true
                        return@launch
                    }
                    is DomainResult.Ok -> {
                        detail = patched.value
                        latestRevision = patched.value.summary.revision
                    }
                }
            }
            // Always pass the latest revision returned by patchGroup into setGroupMembers
            when (val updated = container.groupFacade.setGroupMembers(
                id = groupId,
                baseRevision = latestRevision,
                memberIds = orderedMembers.toList(),
                disabledMemberIds = disabledMembers.filter { it in orderedMembers }.toSet(),
            )) {
                is DomainResult.Ok -> {
                    applyLoaded(updated.value)
                    statusText = "群聊配置已保存"
                    statusError = false
                }
                is DomainResult.Err -> {
                    statusText = updated.error.message
                    statusError = true
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
    ) {
        EditorialHeader(
            title = name.ifBlank { "配置群聊" },
            kicker = "群聊编辑器",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }

            EditorialTextField(name, { name = it }, label = "群聊名称")

            EditorialCard(contentPadding = PaddingValues(16.dp)) {
                Text("发言激活策略", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Spacer(Modifier.height(8.dp))
                SunkenSegmentedBar(
                    items = GroupActivationStrategy.entries.map { it.labelZh() },
                    selectedIndex = strategy.ordinal,
                    onSelect = { strategy = GroupActivationStrategy.entries[it] },
                )
                Spacer(Modifier.height(10.dp))
                EditorialSwitchRow(
                    title = "允许角色连续发言",
                    subtitle = "开启后同一角色可能在多轮中连续说话",
                    checked = allowSelfResponses,
                    onCheckedChange = { allowSelfResponses = it },
                )
            }

            SettingsGroupCard(title = "当前成员与顺序（${orderedMembers.size}）") {
                if (orderedMembers.isEmpty()) {
                    SettingsGroupRow("暂无成员", showDivider = false)
                } else {
                    orderedMembers.forEachIndexed { idx, id ->
                        val ch = allCharacters.firstOrNull { it.id == id }
                        val muted = id in disabledMembers
                        Column {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "${idx + 1}. ${ch?.name ?: id.value}",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (muted) palette.tertiary else palette.ink,
                                    )
                                    Text(if (muted) "已静音" else "参与发言", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                }
                                Text(
                                    if (muted) "取消静音" else "静音",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.secondary,
                                    modifier = Modifier.clickable {
                                        if (muted) disabledMembers.remove(id) else disabledMembers.add(id)
                                    }.padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                                if (idx > 0) {
                                    Text(
                                        "↑",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = palette.ink,
                                        modifier = Modifier.clickable {
                                            val tmp = orderedMembers[idx - 1]
                                            orderedMembers[idx - 1] = orderedMembers[idx]
                                            orderedMembers[idx] = tmp
                                        }.padding(horizontal = 6.dp, vertical = 4.dp),
                                    )
                                }
                                if (idx < orderedMembers.lastIndex) {
                                    Text(
                                        "↓",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = palette.ink,
                                        modifier = Modifier.clickable {
                                            val tmp = orderedMembers[idx + 1]
                                            orderedMembers[idx + 1] = orderedMembers[idx]
                                            orderedMembers[idx] = tmp
                                        }.padding(horizontal = 6.dp, vertical = 4.dp),
                                    )
                                }
                                IconButton(
                                    onClick = { orderedMembers.remove(id); disabledMembers.remove(id) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(StminiIcons.Close, contentDescription = "移除", tint = palette.tertiary, modifier = Modifier.size(15.dp))
                                }
                            }
                            if (idx < orderedMembers.lastIndex) HairlineDivider(insetStart = 16.dp)
                        }
                    }
                }
            }

            val candidates = allCharacters.filter { it.id !in orderedMembers }
            if (candidates.isNotEmpty()) {
                SettingsGroupCard(title = "添加角色到群聊") {
                    candidates.forEachIndexed { idx, ch ->
                        SettingsGroupRow(
                            title = ch.name,
                            subtitle = "${ch.specVersion} · ${ch.containerFormat}",
                            showDivider = idx < candidates.lastIndex,
                            onClick = { orderedMembers.add(ch.id) },
                            trailing = { Text("添加", style = MaterialTheme.typography.labelMedium, color = palette.ink) },
                        )
                    }
                }
            }

            PrimaryCtaButton("保存群聊配置", onClick = ::saveGroup, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(24.dp))
        }
    }
}
