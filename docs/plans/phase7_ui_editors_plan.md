# Phase 7 冻结施工方案（已吸收 6.3 单次前置审核全部修正）

> **适用仓库**：`D:\STmini\stmini_android`（基准提交 `origin/main @ a6d9975`，P1–P6 后端与 64 个 `*Test.kt` 全绿）  
> **前置审核记录**：已由 `gpt-6.3-astra (high)` 完成唯一一次只读核验（`175409a3`），**9 项硬阻断 + 3 条真实生效链路 + 4 项 P0 / 3 项 P1 原版日常缺口 + 4 项砍简项**已全部吸收进本冻结方案，直接开工。  
> **视觉设计规范**：借鉴暖象牙纸编辑风格（`C:\Users\Administrator\.gemini\antigravity-cli\brain\65301de6-83ae-4762-b3c7-6d32dd5f8ccc\scratch\claude_design.md` 及 4 屏参考图 `claude_ref.jpg`）。**合规铁律：只借鉴色彩、字体层级、圆角、留白与排版语言；严禁使用任何 Claude 商标、Logo、星芒图标或原业务素材。**

---

## 0. 架构底线与最小后端补齐清单（仅修 6.3 核实的真实缺口，零破坏现有契约）

1. **严守 6 模块拓扑与既有单测零破坏**：
   - 不改 6 模块依赖方向（`:core-storage`/`:core-llm`/`:core-engine`/`:core-runtime` 仅依赖 `:core-model`）；
   - **完整保留现有 4 个 ViewModel（`CharactersViewModel`、`ChatViewModel`、`ResourcesViewModel`、`SettingsViewModel`）的全部公开方法签名**；
   - **保留全部 64 个既有 `*Test.kt` 文件，零删除；不写脆弱 Compose UI 模拟测试**。
2. **最小后端补齐（总计 < 80 行，全部向后兼容）**：
   - **单 Swipe 删除**（`core-model/Facades.kt` + `core-engine/facade/ChatFacadeImpl.kt`）：
     - 在 `ChatFacade` 新增 `suspend fun deleteSwipe(chatId: ChatId, messageId: MessageId, swipeIndex: Int): DomainResult<Unit>`（提供默认错误或由 `ChatFacadeImpl` 实现：调用已有的 `ChatMessage.withoutSwipe(swipeIndex)` 并持久化刷新会话）。
   - **楼层配图 Swipe 归属 + 单图删除**（`core-model/ImageGenModels.kt` + `core-engine/image/ImageGenFacadeImpl.kt`）：
     - `ImageGenFacade.plan(...)` 增加默认参数 `swipeIndex: Int = 0`（兼容全部旧调用）；`onAssistantReply` 传入 `message.activeSwipeIndex`；生成的 `FloorImageRecord` 写入该 `swipeIndex`；
     - 新增 `suspend fun deleteFloorImage(chatId: ChatId, recordId: String): DomainResult<Unit>`（仅删除目标 `recordId` 记录及其 `mediaId`，绝不调用整会话删除 `deleteChat`）；
     - 新增 `suspend fun rollbackGlobalAppearance(entryId: String, historyIndex: Int): DomainResult<CharAppearanceEntry>`（或 UI 直接对 `globalAppearances` 回滚并调用 `imageGenRepository.saveGlobalAppearances`）。
   - **3 条真实生效链路（绝不做“只存不生效”的假表单）**：
     1. **世界书顶层扫描参数生效**：`ChatFacadeImpl.buildPrompt()` 解析活跃世界书顶层字段（`scan_depth`、`token_budget`、`recursive_scanning`、`case_sensitive`、`match_whole_words`）并传入 `WorldInfoActivationRequest` / `WorldInfoSettings`（以首本显式配置或最小值/合理合并为准，具体按 `WorldInfoActivationRequest` 现有字段对接）。
     2. **默认 Persona 与 Persona 绑定世界书生效**：`ChatFacadeImpl.buildPrompt()` 在 `snapshot.activePersonaId == null` 时自动回退到 `personas.personas.value.firstOrNull { it.isDefault }`；若当前生效 Persona 的 `rawDocument` 中配置了 `worldbookId`（字符串），自动将其加入 `activeIds`；Persona 的 `position`/`depth` 若 `PromptManager` 未单独处理则清晰标注或接入注入点，**不展示不会生效的假字段**。
     3. **自定义向量模型选择生效**：`StminiAppContainer` 增加可持久化的向量模型配置（例如保存在 `settingsRepository` 或专用小 JSON/SharedPreferences：`embeddingProviderId` + `embeddingModelId`），`embeddingIdentity()` 优先读取用户选定的 Provider + Model，未配置时再回退首个启用厂商与模型池首项。
3. **保存协议边界（严禁搞混）**：
   - `JsonPatchHelper` **仅用于资产 `RawJsonDocument` 的 `FieldPatch`**（`PatchExpected.Present/Absent` 是前置期望值，`PatchValue.Set` 写入、`PatchValue.Remove` 删除；修改多个字段前跳过未变动路径）；
   - 变量读写走 `ScopedVariableRepository.read/write`（传 `RawJsonDocument`、`scopeEpoch`、`baseRevision`），**必须显式判断 `VariableCommitResult.Committed` / `Conflict` / `ExpiredEpoch`**，绝不能把 `DomainResult.Ok(Conflict)` 当保存成功；
   - 脚本树现代命名空间通过 `ScriptTreeRepository.readDocumentWithRevision()` 获取当前 `revision` 后再调 `replaceTrees(trees, baseRevision)`，不混入旧 `th_scripts`；角色卡内置脚本走 `readCard/writeCard` 再回写角色文档；
   - 记忆、柏宝绘配置/外貌/楼层图分别走 `memoryFacade` / `imageGenFacade` / `imageGenRepository` 原生接口，不做万能补丁框架。

---

## 1. 暖象牙纸编辑风格设计系统（Step 7.1）

### 1.1 `app/src/main/kotlin/com/stmini/app/theme/StminiTheme.kt`
- **浅色暖纸色板**：`canvas=#FAF9F5`、`surface=#FFFFFF`、`surfaceSunk=#F0EEE6`、`ink=#141413`、`secondary=#5E5D59`、`tertiary=#8A8880`、`hairline=#E6E3DA`、`clay=#D97757`（克制焦点/指示点，不铺按钮不染链接）、`cta=#141413`、`ctaInk=#FAF9F5`、`danger=#B94A3B`、`success=#3F6F4E`。
- **深色暖炭色板**：`canvas=#191917`、`surface=#222220`、`surfaceSunk=#2B2A27`、`ink=#F2F0E8`、`secondary=#A8A59D`、`tertiary=#7A7770`、`hairline=#383733`、`clay=#D97757`、`cta=#F2F0E8`、`ctaInk=#141413`。
- **字体层级**：`FontFamily.Serif` 用于 AI/角色回复正文（`17sp/27sp`）、主屏 Display 标题（`30sp/38sp`）、章节/弹窗标题（`21sp/28sp Bold`）；`FontFamily.SansSerif` 用于控件、行标题（`16sp SemiBold`）、表单正文（`15sp/22sp`）、用户气泡（`15-16sp`）、元信息（`12sp`）、眉标（`11sp`）。
- **零 Claude 商标 / Logo / 星芒图标**；仅使用 Material 3 核心图标 `Icons.Outlined.*` / `Icons.AutoMirrored.Outlined.*`，不加 `material-icons-extended`。

### 1.2 `app/src/main/kotlin/com/stmini/app/ui/StminiComponents.kt`
- `EditorialHeader`、`HairlineDivider`、`EditorialCard`（`r18` + `1dp hairline` + 零阴影）、`SettingsGroupCard` + `SettingsGroupRow`（`54dp` 高度 + `16dp` 缩进细线）、`HairlineListRow`（`40dp` `r10` 细线徽标）、`SunkenSegmentedBar` + `SunkenChip`、`PrimaryCtaButton`（每屏至多 1 个近黑主钮）、`SecondaryOutlineButton`、`EditorialTextField`、`EditorialSwitchRow`、`StatusBanner`、`ConfirmDeleteDialog`。
- `JsonPatchHelper.buildPatch(document, revision, updates)`（严格用 `PatchExpected.Present/Absent` + `PatchValue.Set/Remove`）。

### 1.3 `app/src/main/kotlin/com/stmini/app/navigation/StminiNavGraph.kt`
- 极简底部导航栏（实心 `canvas` + 顶部 `1dp hairline`，4 主 Tab：`chat`/`characters`/`resources`/`settings`，选中态 `ink` + 底部小圆点；**进入二级编辑页自动隐藏底栏**）。
- 完整二级路由：
  - `editor/character/{characterId}` → `CharacterEditorScreen`
  - `editor/character/{characterId}/worldbook` → `WorldbookEditorScreen`（**复用编辑角色卡内置 `character_book`**）
  - `editor/character/{characterId}/regex` → `CharacterRegexScreen`（**角色卡内置 `extensions.regex_scripts` 编辑与 JSON 导入导出**）
  - `editor/group/{groupId}` → `GroupEditorScreen`
  - `editor/worldbook/{worldbookId}` → `WorldbookEditorScreen`
  - `editor/preset/{presetId}` → `PresetEditorScreen`
  - `editor/regex/{regexId}` → `RegexEditorScreen`
  - `editor/persona/{personaId}` → `PersonaEditorScreen`
  - `editor/quickreply/{quickReplyId}` → `QuickReplyEditorScreen`

---

## 2. 聊天页完整升级（Step 7.2：`feature/chat/ChatScreen.kt` + `ChatViewModel.kt`）

1. **顶栏与会话管理**：
   - 会话切换弹窗（标题、消息数、切换、删除、新建跳转角色页）；
   - 群聊时显示「下一轮发言」菜单（自动或强制指定成员，`chatFacade.triggerGroupTurn`）；
   - **会话资源绑定弹窗**（选择当前 Persona 与绑定世界书列表，传**会话 `summary.revision`** 调 `chatFacade.bindSessionResources`）；
   - **变量快捷弹窗**：支持查看/编辑 **全局 / 当前角色 / 当前聊天 / 当前楼层（含 `swipeId`） / 预设** 作用域变量（走 `ScopedVariableRepository`，严格处理 `Committed`/`Conflict`/`ExpiredEpoch`）；
   - 更多菜单：预览 Prompt（估算 Token、生效世界书、System/Conversation 分段）、蒸馏当前会话记忆、重建卡片宿主。
2. **暖纸编辑流消息列表**：
   - AI/角色回复：**无气泡**，`FontFamily.Serif 17sp/27sp` 直接铺在暖纸上，轻量 Markdown 排版（标题/粗体/斜体/行内代码/代码块沉底卡片/引用）；
   - 思维链折叠块：识别 `streamingDraftThinking`、`extra["thinking"]` 或正文 `<think>...</think>`，默认折叠为沉底胶囊；
   - 用户消息：右对齐沉底 `#F0EEE6` `r18` 气泡；
   - **楼层操作行**：复制、编辑、重生成、Swipe 切换（`← 2/3 →`）+ **删除当前 Swipe**（当 `swipes.size > 1` 时可用，调 `chatFacade.deleteSwipe`）、朗读/停止朗读、分支、**查看/编辑该楼层变量**（`VariableScopeKind.MESSAGE` + `chatId` + `messageId` + `swipeId = activeSwipeIndex`）、**手动柏宝绘配图**（传 `swipeIndex = message.activeSwipeIndex`）、删除消息（确认弹窗）。
3. **自动内嵌社区 HTML 卡片**：
   - 检测含 `<html`/`<script`/`<style`/`<div`/`<iframe`/`<!doctype` 的楼层，自动提交最新卡片到 `WebViewHostCoordinator`，展示于白色 `r18` 细线卡片容器（顶栏状态 + 刷新/重建宿主/收起展开），每楼也支持手动点「渲染卡片」。
4. **柏宝绘楼层配图与灯箱（严格按 `swipeIndex` 匹配）**：
   - 按 `chatId` + `messageId` + `record.swipeIndex == message.activeSwipeIndex` 展示对应楼层当前 Swipe 的配图卡片（不串候选图）；
   - 支持 `QUEUED`/`GENERATING`（可取消 `cancel`）、`FAILED`（错误+重试）、`CANCELLED`（重绘）、`READY`（按 `displaySize`/`immersiveDisplay` 从 `mediaAttachmentStore` 解码展示）；
   - 全屏灯箱弹窗：放大查看、完整配方（`ImageGenMeta` + prompt/negative/nl + seed）、SAF 保存图片、同词重绘（`regenerate`）、编辑提示词重绘（`editAndRegenerate`）、AI 重写提示词（`rewritePrompt`）、**删除单张配图**（调用 `deleteFloorImage(chatId, record.id)`，绝不删整聊）。
5. **快捷回复条与悬浮胶囊输入栏**：
   - **快捷回复条**：只展示**已启用（激活）**的快捷回复集中 **`isHidden != true`** 的按钮（集合启用开关存储在集合文档顶层 `enabled` 或轻量 UI 启用列表，默认首个或 `enabled != false`）；点击按原版语义执行：
     - 若 `message` 以 `/` 开头：直接走 `stscriptExecutor.execute(...)`；
     - 若 `injectInput == true`：插入输入框（`placeBeforeInput == true` 插到前面，否则追加后面），若 `disableSend != true` 且用户选择立即发送则发送，否则保留在输入框草稿；
     - 若 `disableSend == true`（且非 `injectInput`）：填入输入框不自动发送；
     - 否则直接发送消息。
   - **待发附件条** + **悬浮白色 `r28` 胶囊输入栏**（`56dp` 最小高 + 实心暖纸底垫）：`+` 附件选择 + 文本/斜杠命令输入 + 单枚近黑圆钮（生成中为「停止生成」，空闲为「发送」，旁侧提供「继续生成」）。

---

## 3. 角色与群聊完整管理与编辑（Step 7.3：`feature/characters/`）

1. **`CharactersScreen.kt`**：
   - 顶部搜索框 + `角色` / `群聊` 切换；主钮「导入角色卡」，次钮「新建角色」「新建群聊」；
   - 角色列表（`HairlineListRow`）：点行开聊，操作项含「编辑」「导出（PNG/CharX/BYAF/JSON）」「删除（确认弹窗）」；保留导入报告弹窗；
   - 群聊列表：点行开聊，操作项含「配置群聊」「删除（确认弹窗）」。
2. **`CharacterEditorScreen.kt`**：
   - 兼容 V1（根路径）与 V2/V3（`data.*` 路径），通过 `JsonPatchHelper` + `characterFacade.patchCharacter` 无损保存：`name`、`creator`、`description`、`personality`、`scenario`、`first_mes`、`mes_example`、`system_prompt`、`post_history_instructions`、`creator_notes`、`alternate_greetings`（动态增删改列表）、`tags`；
   - **入口 1：编辑角色卡内置世界书（P0）** → 跳转 `editor/character/{id}/worldbook`，直接编辑卡片内的 `character_book.entries`（无则初始化 `character_book`），随卡无损导出；
   - **入口 2：编辑角色卡内置正则（P0）** → 跳转 `editor/character/{id}/regex`，直接编辑 `extensions.regex_scripts`（支持新增/启停/编辑/删除/JSON 导入导出），随卡无损导出；
   - **入口 3：绑定独立世界书** → 勾选独立世界书，传 `activeWorldbookState.revision` 调 `resourceFacade.setCharacterWorldbookBindings`；
   - 顶部提供快捷「保存」「导出」。
3. **`GroupEditorScreen.kt`**：
   - 严格按 `JvmGroupChatSettingsRepositories.kt` 实际字段保存：`name`、`activationStrategy`（枚举名 `NATURAL`/`LIST`/`POOLED`/`MANUAL`）、`allowSelfResponses`（布尔，**不是** `allow_self_responses`）；
   - 先调用 `groupFacade.patchGroup` 获取**新返回的 `updated.summary.revision`**，再传入该最新 `revision` 调用 `groupFacade.setGroupMembers(id, latestRevision, memberIds, disabledMemberIds)` 保存成员增删、排序、静音开关！

---

## 4. 资源中心、5 大独立编辑器、记忆中心、柏宝绘中心、扩展中心（Step 7.4：`feature/resources/`）

### 4.1 `ResourcesScreen.kt`（8 分区 `SunkenSegmentedBar`）
1. **世界书**：新建、JSON 导入、全局启用开关（传 `activeWorldbookState.revision`）、进 `WorldbookEditorScreen`、导出、确认删除。
2. **预设**：新建、JSON 导入、一键激活、进 `PresetEditorScreen`、导出、确认删除。
3. **正则**：新建、**JSON 导入（支持单条或数组）**、启用开关、进 `RegexEditorScreen`、**JSON 导出**、确认删除。
4. **人设（Persona）**：新建、设为默认（同步清除旧默认 `isDefault = false` 再置当前 `isDefault = true`，复用 `ResourcesViewModel.setPersonaDefault`）、进 `PersonaEditorScreen`、确认删除。
5. **快捷回复**：新建、JSON 导入、集合启用开关（决定是否出现在聊天栏）、进 `QuickReplyEditorScreen`、导出、确认删除。
6. **BASS 记忆中心**：
   - 切换 `全局` / `当前聊天` 作用域；
   - **Recall Atoms 可读卡片列表**：展示类型、正文、触发词、`locked`/`alwaysOn`，支持新增/编辑/开关/删除；
   - **RecallProfile 表单**：访问策略、容量、自动蒸馏开关、蒸馏间隔、Core 核心记忆、保存；
   - 召回查询预览（结构化命中列表）、Checkpoint 查看、手动蒸馏当前会话、压缩全局记忆。
7. **柏宝绘中心（BaiBai Center）**：
   - **角色外貌库**：切换「全局冻结档案」与「当前聊天档案」；CRUD 直接走 `imageGenRepository.saveGlobalAppearances` / `chatAppearances` / `saveChatAppearances`；支持 8 字段 + `raw`/`nl`/`locked` 编辑、一键提升聊天档案为全局冻结、查看变更历史并回滚（聊天级走 `imageGenFacade.rollbackAppearance(chatId, ...)`，全局级直接从 `history[i].before` 恢复并保存）；
   - **画师串与参考图**：画师串（`ArtistPreset`）增删改；
     - **NAI Vibe 参考图（已修 6.3 #8 硬阻断）**：SAF 选图存 `mediaAttachmentStore` 后，提供显式**「按当前 NAI 模型编码 Vibe」按钮**调用 `container.imageGenClient.encodeVibe(endpoint, model, bytes)`，将返回编码写入 `vibe.encodedByModel[vibeModelKey(model)]`（显示已编码模型标签，未编码给出清晰提示）；
     - **NAI 精准参考图**：SAF 选图存 `mediaAttachmentStore` + 类型/强度/保真度增删改；
   - **图库总览**：聚合全部聊天 `FloorImageRecord` 展示缩略图，点开灯箱查看配方/保存/重绘/**单图删除（`deleteFloorImage`）**。
8. **扩展中心（Extensions）**：
   - **变量树管理器（补齐 P0 全部作用域）**：支持切换 `GLOBAL` / `CHARACTER` / `CHAT` / `MESSAGE`（可选楼层与 swipeId）/ `PRESET` / `EXTENSION`，经 `ScopedVariableRepository.read/write` 读写，严格处理 `VariableCommitResult.Committed` / `Conflict` / `ExpiredEpoch`；
   - **酒馆助手脚本树（已修 6.3 #5 硬阻断）**：
     - 现代脚本树通过 `scriptTreeRepository.readDocumentWithRevision()` 加载 `document + revision`，编辑/新增/开关/删除后传该 `revision` 调 `replaceTrees(trees, revision)` 保存；
     - 旧 `th_scripts` 单独只读/独立展示，不混入现代树；
     - 角色卡自带脚本通过 `scriptTreeRepository.readCard` / `writeCard` 并写回角色文档；
   - **STscript 调试台** + WebView 宿主状态/重置按钮。

### 4.2 5 大独立完整编辑器（全部严格对齐引擎解析器真实字段）
1. **`WorldbookEditorScreen.kt`（支持独立世界书 + 角色卡内置 `character_book` 双模式，已修 6.3 #3 硬阻断）**：
   - 顶栏编辑名称 + 全局扫描参数（`scan_depth`/`token_budget`/`recursive_scanning`/`case_sensitive`/`match_whole_words`，已在后端接入实际扫描生效）；
   - 搜索过滤 + 新增条目 + 列表（按**实际存储键/数组下标**定位，不把 UID 当数组下标）；
   - **无损回写规则**：编辑条目时保留原 `JsonObject` 与所有未知字段；若原条目字段在 `extensions` 下则回写到 `extensions` 同名键，否则写回原位置；若原条目使用 `enabled`（如 V2/V3 角色书）则同步反向写入 `enabled = !disabled` 并保持 `keys`/`secondary_keys`/`insertion_order` 与原条目键名一致；
   - **条目完整表单**：主字段（`comment`、主关键词、次关键词、`selectiveLogic`、`content`、`constant`、`selective`、`disabled`、`position` 0–7、`depth`、`role`、`order`、`probability`、`sticky`、`cooldown`、`delay`、`ignoreBudget`、`excludeRecursion`、`preventRecursion`、`outletName`）+ **折叠高级区（P1）**：`useProbability`、`scanDepth`、`caseSensitive`、`matchWholeWords`、`group`、`groupWeight`、`groupOverride`、`delayUntilRecursion`。
2. **`PresetEditorScreen.kt`（已修 6.3 #4 硬阻断）**：
   - 基础采样参数（`temperature`、`top_p`、`top_k`、`openai_max_tokens`、`presence_penalty`、`frequency_penalty`）；
   - **Prompt Manager 正确结构读写**：
     - 定位目标 `prompt_order` 分组（按 `OpenAiPresetParser` 相同优先规则：`character_id == "100001"` / `"100000"` / 首组，若缺失则创建默认组 `100001`），**保留其他 `character_id` 分组和未知字段不动**；
     - 排序上移/下移与启停开关写回目标组的 `order: [{identifier, enabled}]`；
     - 正文/名称/role/position/depth/order 编辑与新增/删除写回顶层 `prompts` 数组（通过 `identifier` 与 `order` 关联）；
   - Utility Prompts 折叠区（`system_prompt`、`jailbreak_prompt`、`new_chat_prompt`、`impersonation_prompt`、`wi_format`、`scenario_format`、`personality_format`）。
3. **`RegexEditorScreen.kt`（支持全局正则 + 角色卡正则编辑 + JSON 导入导出）**：
   - 完整字段：`name`/`scriptName`、`findRegex`、`replaceString`、`trimStrings`、`placement` 多选（1/2/3/5/6）、`substituteRegex`（0/1/2）、`disabled`、`markdownOnly`、`promptOnly`、`runOnEdit`、`minDepth`、`maxDepth`；
   - 单条替换快速试跑（明确标注「单条正则替换试跑」，调用 `RegexEngine.run`）。
4. **`PersonaEditorScreen.kt`**：
   - 名称 `name`、默认人设开关 `isDefault`（同步清除旧默认）、多行 `description`、绑定世界书选择 `worldbookId`（已接入 `ChatFacadeImpl.buildPrompt()` 生效）。
5. **`QuickReplyEditorScreen.kt`（已修 6.3 #2 + P0 缺口）**：
   - 集合名称 + 集合启用开关；
   - 按钮列表（`qrList`）增删改排序：标签 `label`、执行内容 `message`（纯文本或 `/STscript`）、提示 `title`、**隐藏按钮 `isHidden`**、显示标签 `showLabel`、**不自动发送 `disableSend`**、**插入输入框 `injectInput`**、**插入到输入框前 `placeBeforeInput`**。

---

## 5. 设置页全面升级（Step 7.5：`feature/settings/SettingsScreen.kt`）

1. **整库一键无损备份 / 恢复（置顶卡片）**：
   - 含 Key 开关（明文 JSON 提示）+ 导出 `.stmini.zip`（SAF `CreateDocument`）；
   - 覆盖恢复 / 合并恢复单选 + 覆盖二次确认框 + 导入恢复（SAF `OpenDocument`）；
   - 结构化 `BackupReport` 弹窗（`restoredKeys`、`skippedKeys`、`blobsCount`、`restoredConfigs`、`includedSecrets`、`warnings`）。
2. **AI 连接、多厂商与向量模型**：
   - 多厂商切换/新增/编辑/删除（空 API Key 直接放行本地服务）、拉取远端模型点选；
   - **真实生效的向量模型选择器**：从已配置的 Provider + PoolEntry（或手填模型名）选定 Embedding 渠道并持久化，供 `StminiAppContainer.embeddingIdentity()` 实际读取生效；
   - 折叠式高级区：models.dev 目录刷新、多 Key 模型池（含 Vision/PDF 覆盖与 7 项采样参数）、路由配置、自定义 Headers、路由预览、四步连通性诊断、请求日志（支持清空）。
3. **柏宝绘出图渠道配置（已修 6.3 #7 硬阻断）**：
   - 后端切换：`NovelAI` / `ComfyUI`；
   - 通用参数：`autoPlanOnReply`、`autoGenerateImages`、`convertToJpg`、`maxImagesPerTurn`、`displaySize`、`immersiveDisplay`、`customPlannerPrompt`；
   - **剧情规划副渠道选择**：`plannerModelId` 从 `aiGatewayFacade.poolEntries` 下拉选择并写入 **`entry.id.value`**（匹配 `ImageGenFacadeImpl` 真实的 `PoolEntryId` 语义），同步写入 `plannerChannelProviderId`；
   - **NovelAI 区块**：多接入点增删改（保存 Key 到 `secretStore` 时**同步写 `endpoint.secretRef = "nai_ep:${endpoint.id}"`**）；多方案增删改 + **「设为当前生效方案」按钮（将所选 `NaiPlan` 置顶到列表索引 0，直接匹配 `OkHttpImageGenClient` 取首方案语义，列表明确标注「当前生效」）**；方案字段覆盖模型、采样器、噪声、步数、Scale、CFG Rescale、画幅、自然语言、画师串、`qualityTagsOverride`、`negativeOverride`、勾选已编码 Vibes 与精准参考图；
   - **ComfyUI 区块**：服务器增删改（支持明文 `http://` + 拉取 `/object_info` 模型）；预设增删改（`ILLUSTRATION`/`COMIC`、`SIMPLE` 简易参数表单 vs `CUSTOM` 工作流 JSON）+ **「设为当前生效」按钮（同步将所选预设与其所属服务器置顶到索引 0，确保所选即所跑）**。
4. **语音朗读（TTS）** + **外观与偏好**（暖纸浅色 / 暖炭深色 / 跟随系统）。

---

## 6. 完工验收门禁

```powershell
.\gradlew.bat :core-model:test :core-storage:test :core-llm:test :core-engine:test :core-runtime:test :app:testDebugUnitTest :app:assembleDebug --no-daemon
git diff --check
```
- 全部 64 个既有 `*Test.kt` 零删除、100% 通过（新增的最小后端能力可补简洁 JVM 单测）；
- `:app:assembleDebug` 编译成功；
- 产出干净本地 commit（未 push）。
