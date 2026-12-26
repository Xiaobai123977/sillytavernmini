package com.stmini.app.feature.characters

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialCard
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.StminiIcons
import com.stmini.core.storage.codec.Ccv3AssetEntry
import com.stmini.core.storage.codec.Ccv3ExtendedMetadata

/**
 * Collapsed-by-default CCv3 extended metadata editor card. Mutations are reported via [onChange]
 * so the host character editor can apply them losslessly on save.
 */
@Composable
fun Ccv3MetadataEditorSection(
    metadata: Ccv3ExtendedMetadata,
    onChange: (Ccv3ExtendedMetadata) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    var expanded by remember { mutableStateOf(false) }
    var newLanguageTag by remember { mutableStateOf("") }

    EditorialCard(modifier = modifier, contentPadding = PaddingValues(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "CCv3 扩展元数据（多语言备注 / 来源 / 资产）",
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.ink,
                )
                Text(
                    "昵称 · ${metadata.creatorNotesMultilingual.size} 种语言备注 · ${metadata.source.size} 条来源 · ${metadata.assets.size} 个资产",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )
            }
            Text(
                if (expanded) "收起" else "展开",
                style = MaterialTheme.typography.labelMedium,
                color = palette.clay,
            )
        }

        if (expanded) {
            Spacer(Modifier.height(12.dp))
            EditorialTextField(
                value = metadata.nickname,
                onValueChange = { onChange(metadata.copy(nickname = it)) },
                label = "昵称 (nickname)",
                placeholder = "角色别名或昵称",
            )

            Spacer(Modifier.height(14.dp))
            Text("多语言作者备注 (creator_notes_multilingual)", style = MaterialTheme.typography.labelLarge, color = palette.ink)
            metadata.creatorNotesMultilingual.entries.toList().forEach { entry ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    EditorialTextField(
                        value = entry.key,
                        onValueChange = { newKey ->
                            val updated = LinkedHashMap<String, String>()
                            metadata.creatorNotesMultilingual.forEach { (k, v) ->
                                updated[if (k == entry.key) newKey.trim() else k] = v
                            }
                            onChange(metadata.copy(creatorNotesMultilingual = updated))
                        },
                        label = "语言标签",
                        placeholder = "zh / en / ja",
                        modifier = Modifier.weight(0.32f),
                    )
                    EditorialTextField(
                        value = entry.value,
                        onValueChange = { newValue ->
                            onChange(metadata.copy(creatorNotesMultilingual = metadata.creatorNotesMultilingual + (entry.key to newValue)))
                        },
                        label = "备注内容",
                        singleLine = false,
                        minLines = 2,
                        maxLines = 6,
                        modifier = Modifier.weight(0.56f),
                    )
                    IconButton(
                        onClick = { onChange(metadata.copy(creatorNotesMultilingual = metadata.creatorNotesMultilingual - entry.key)) },
                        modifier = Modifier.weight(0.12f),
                    ) {
                        Icon(StminiIcons.Trash, contentDescription = "删除语言备注", tint = palette.danger, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EditorialTextField(
                    value = newLanguageTag,
                    onValueChange = { newLanguageTag = it },
                    label = "新增语言标签（如 zh、en、ja）",
                    modifier = Modifier.weight(1f),
                )
                SecondaryOutlineButton(
                    text = "添加语言",
                    onClick = {
                        val tag = newLanguageTag.trim()
                        if (tag.isNotEmpty() && tag !in metadata.creatorNotesMultilingual) {
                            onChange(metadata.copy(creatorNotesMultilingual = metadata.creatorNotesMultilingual + (tag to "")))
                            newLanguageTag = ""
                        }
                    },
                )
            }

            Spacer(Modifier.height(14.dp))
            Text("来源 (source)", style = MaterialTheme.typography.labelLarge, color = palette.ink)
            metadata.source.forEachIndexed { index, url ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    EditorialTextField(
                        value = url,
                        onValueChange = { next -> onChange(metadata.copy(source = metadata.source.toMutableList().also { it[index] = next })) },
                        label = "来源 #${'$'}{index + 1}（URL 或标签）",
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onChange(metadata.copy(source = metadata.source.toMutableList().also { it.removeAt(index) })) }) {
                        Icon(StminiIcons.Trash, contentDescription = "删除来源", tint = palette.danger, modifier = Modifier.size(18.dp))
                    }
                }
            }
            SecondaryOutlineButton("新增来源", onClick = { onChange(metadata.copy(source = metadata.source + "")) })

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("资产描述 (assets)", style = MaterialTheme.typography.labelLarge, color = palette.ink)
                SecondaryOutlineButton(
                    "新增资产",
                    onClick = { onChange(metadata.copy(assets = metadata.assets + Ccv3AssetEntry(type = "icon", name = "main", ext = "png"))) },
                )
            }
            metadata.assets.forEachIndexed { index, asset ->
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("资产 #${'$'}{index + 1}", style = MaterialTheme.typography.bodySmall, color = palette.secondary, modifier = Modifier.weight(1f))
                        IconButton(onClick = { onChange(metadata.copy(assets = metadata.assets.toMutableList().also { it.removeAt(index) })) }) {
                            Icon(StminiIcons.Trash, contentDescription = "删除资产", tint = palette.danger, modifier = Modifier.size(18.dp))
                        }
                    }
                    fun updateAsset(transform: (Ccv3AssetEntry) -> Ccv3AssetEntry) {
                        val next = metadata.assets.toMutableList().also { it[index] = transform(asset) }
                        onChange(metadata.copy(assets = next))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        EditorialTextField(asset.type, { v -> updateAsset { it.copy(type = v) } }, label = "type", modifier = Modifier.weight(1f))
                        EditorialTextField(asset.ext, { v -> updateAsset { it.copy(ext = v) } }, label = "ext", modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(asset.name, { v -> updateAsset { it.copy(name = v) } }, label = "name")
                    Spacer(Modifier.height(6.dp))
                    EditorialTextField(asset.uri, { v -> updateAsset { it.copy(uri = v) } }, label = "uri（embeded:// / https:// / __asset: 等）")
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("群聊专属开场白 (group_only_greetings)", style = MaterialTheme.typography.labelLarge, color = palette.ink)
                SecondaryOutlineButton("新增一条", onClick = { onChange(metadata.copy(groupOnlyGreetings = metadata.groupOnlyGreetings + "")) })
            }
            metadata.groupOnlyGreetings.forEachIndexed { index, greeting ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    EditorialTextField(
                        value = greeting,
                        onValueChange = { next -> onChange(metadata.copy(groupOnlyGreetings = metadata.groupOnlyGreetings.toMutableList().also { it[index] = next })) },
                        label = "群聊开场白 #${'$'}{index + 1}",
                        singleLine = false,
                        minLines = 2,
                        maxLines = 6,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onChange(metadata.copy(groupOnlyGreetings = metadata.groupOnlyGreetings.toMutableList().also { it.removeAt(index) })) }) {
                        Icon(StminiIcons.Trash, contentDescription = "删除群聊开场白", tint = palette.danger, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}
