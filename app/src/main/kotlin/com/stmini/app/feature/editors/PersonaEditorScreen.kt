package com.stmini.app.feature.editors

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.model.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Composable
fun PersonaEditorScreen(
    container: StminiAppContainer,
    personaId: PersonaId,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = StminiThemeTokens.palette
    val worldbooks by container.resourceFacade.worldbooks.collectAsState()

    var detail by remember(personaId) { mutableStateOf<PersonaDetail?>(null) }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var isDefault by remember { mutableStateOf(false) }
    var boundWorldbookId by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }

    LaunchedEffect(personaId) {
        when (val r = container.resourceFacade.getPersona(personaId)) {
            is DomainResult.Err -> { statusText = r.error.message; statusError = true }
            is DomainResult.Ok -> {
                detail = r.value
                name = r.value.summary.name
                description = r.value.description
                isDefault = r.value.summary.isDefault
                boundWorldbookId = ((r.value.rawDocument.root as? JsonObject)?.get("worldbookId") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
            }
        }
    }

    fun save() {
        val cur = detail ?: return
        scope.launch {
            // Clear other defaults first if enabling default on this persona
            if (isDefault) {
                for (other in container.resourceFacade.personas.value.filter { it.isDefault && it.id != personaId }) {
                    val otherDetail = (container.resourceFacade.getPersona(other.id) as? DomainResult.Ok)?.value ?: continue
                    val p = JsonPatchHelper.buildPatch(
                        otherDetail.rawDocument,
                        otherDetail.summary.revision,
                        listOf(listOf("isDefault") to JsonPrimitive(false)),
                    )
                    if (p != null) container.resourceFacade.patchPersona(other.id, p)
                }
            }
            val patch = JsonPatchHelper.buildPatch(
                cur.rawDocument,
                cur.summary.revision,
                listOf(
                    listOf("name") to JsonPrimitive(name.trim().ifBlank { cur.summary.name }),
                    listOf("description") to JsonPrimitive(description),
                    listOf("isDefault") to JsonPrimitive(isDefault),
                    listOf("worldbookId") to boundWorldbookId?.takeIf(String::isNotBlank)?.let(::JsonPrimitive),
                ),
            )
            if (patch == null) { statusText = "无改动"; statusError = false; return@launch }
            when (val r = container.resourceFacade.patchPersona(personaId, patch)) {
                is DomainResult.Ok -> { detail = r.value; statusText = "人设已保存"; statusError = false }
                is DomainResult.Err -> { statusText = r.error.message; statusError = true }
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
            title = name.ifBlank { "编辑人设" },
            kicker = "用户人设",
            onBack = onBack,
            useDisplayStyle = false,
        )
        HairlineDivider()
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            statusText?.let { StatusBanner(it, isError = statusError, onDismiss = { statusText = null }) }
            EditorialTextField(name, { name = it }, label = "名称")
            EditorialSwitchRow(
                title = "设为默认人设 (isDefault)",
                subtitle = "新会话未单独绑定人设时将自动使用默认人设",
                checked = isDefault,
                onCheckedChange = { isDefault = it },
            )
            EditorialTextField(description, { description = it }, label = "人设描述", singleLine = false, minLines = 5, maxLines = 14)

            SettingsGroupCard(title = "绑定世界书（worldbookId，随人设自动生效）") {
                Row(
                    Modifier.fillMaxWidth().clickable { boundWorldbookId = null }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = boundWorldbookId == null, onClick = { boundWorldbookId = null })
                    Text("不绑定", style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                }
                worldbooks.forEachIndexed { idx, wb ->
                    HairlineDivider(insetStart = 16.dp)
                    Row(
                        Modifier.fillMaxWidth().clickable { boundWorldbookId = wb.id.value }.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = boundWorldbookId == wb.id.value, onClick = { boundWorldbookId = wb.id.value })
                        Column {
                            Text(wb.name, style = MaterialTheme.typography.bodyMedium, color = palette.ink)
                            Text("${wb.entryCount} 条目", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                    }
                }
            }

            PrimaryCtaButton("保存人设", onClick = ::save, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(24.dp))
        }
    }
}
