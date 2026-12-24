# Phase 7.5 冻结施工方案（已吸收 6.3 单次前置审核全部修正）

> **适用仓库**：`D:\STmini\stmini_android`（基准提交 `93320f6`）  
> **前置审核**：已由 `gpt-6.3-astra (high)` 完成唯一一次只读审查（`6f7825a2`），全部 4 项硬阻断与核心体验补充已吸收进本冻结方案，直接交给 **氦（Gemini Helium High）** 施工。  
> **视觉与交互原则**：保持暖象牙纸编辑美学（`#FAF9F5`/`#FFFFFF`/`#F0EEE6`/`#141413`/`#E6E3DA`/`#D97757` + 暖炭深色、零 Claude 商标/Logo/星芒），引入 BASS 交互理念（3 Tab + 对话列表进全屏沉浸续聊页 + 资源抽屉与角色高清头像 + 0→1→2 级分层设置），不抄 Telegram 蓝气泡皮，不加多余防御或强制输入确认删除。

---

## 0. 铁律与零破坏边界

1. 严守 6 模块依赖拓扑；不新增任何 Gradle 依赖。
2. 完整保留 4 个既有 ViewModel 公开签名（`CharactersViewModel`、`ChatViewModel`、`ResourcesViewModel`、`SettingsViewModel`）及全部 66 套 `*Test.kt` 零删除。
3. 不写脆弱 Compose UI 模拟测试；仅对新增头像原子存取/删除及 `lastMessagePreview` 补轻量纯 JVM 单元测试。

---

## 1. 后端极简补齐（已修 6.3 #1 #2 #4 硬阻断）

### 1.1 高清角色头像原子存取与删除（无孤儿 blob）
- `core-model/Ports.kt`（`CharacterRepository`）& `core-model/Facades.kt`（`CharacterFacade`）新增向后兼容默认方法：
  - `suspend fun getAvatarBytes(id: CharacterId): DomainResult<ByteArray?> = DomainResult.Ok(null)`
  - `suspend fun setAvatarBytes(id: CharacterId, bytes: ByteArray?): DomainResult<CharacterDetail> = DomainResult.Err(DomainError.Validation("unsupported", "Avatar update unsupported"))`
- `core-engine/facade/CharacterFacadeImpl.kt`：透传 `getAvatarBytes` / `setAvatarBytes` 到 `repository`。
- `core-storage/repository/JvmCharacterRepository.kt`：
  - `Record` 增加 `hasCustomAvatar: Boolean = false`（持久化在主快照 JSON 中，列表发布零读盘开销），自定义头像字节存于 `RecoverableBlobStore` 独立键 `"character_avatar:${id.value}"`（天然纳入 P6B 流式整库备份/恢复）；
  - **原子提交与零孤儿保障**：
    - `setAvatarBytes(id, bytes)`：更新 `Record.hasCustomAvatar` 与 `updatedAtEpochMs`，通过 `blobs.commitBatch(puts, deletes)` **在单次原子提交中同时落盘 `STORAGE_KEY` 与增/删 `"character_avatar:${id.value}"`**（若在 `transactionRunner` 内则暂存同批提交）；任一失败回滚内存 `records`，不留孤儿 blob；
    - `delete(id)`：**在单次 `blobs.commitBatch` 中同时提交删后的 `STORAGE_KEY` 与删除 `"character_avatar:${id.value}"`**（若在 `transactionRunner` 内同步 stage 删除，确保事务回滚一致、无孤儿残留）；
    - `reloadFromStore()`：重新加载 `STORAGE_KEY` 快照后自然同步 `hasCustomAvatar` 标记；
  - `getAvatarBytes(id)` 读取优先级（后台调用，单张头像条目提取受 32 MiB 上限保护，解码异常优雅回退首字徽标）：
    1. 若 `record.hasCustomAvatar` → 读 `blobs.read("character_avatar:${id.value}")`；
    2. 若 `record.containerFormat == PNG` 且 `record.originalContainer != null` → 直接返回 `record.originalContainer`；
    3. 若 `record.containerFormat == CHARX || BYAF` 且 `record.originalContainer != null` → 流式扫描 ZIP 仅提取匹配 `record.mainAssetPath`（或首个 `icon`/`main` 图片条目，单条限制 32 MiB，不整包解压）；
    4. 否则返回 `null`。
  - `summary(id, record)` 的 `hasAvatar` 同步修正：`record.hasCustomAvatar || (record.containerFormat == CardContainerFormat.PNG && record.originalContainer != null) || record.mainAssetPath != null || data.string("avatar").isNotEmpty()`。

### 1.2 会话最新消息摘要零阻塞透出（已修 6.3 #2 硬阻断）
- `core-model/AssetModels.kt` 的 `ChatSessionSummary` 新增带默认值的向后兼容字段：`val lastMessagePreview: String = ""`（所有既有调用方零破坏）；
- `core-storage/repository/JvmGroupChatSettingsRepositories.kt`（`JvmChatRepository`）：构造 `ChatSessionSummary` 时直接从内存中已持有的 `messages.lastOrNull { !it.isHidden }?.text` 剥离 `<think>...</think>` 与换行后截取前 80 字填入 `lastMessagePreview`，**列表渲染零额外 I/O、零主线程卡顿**。

### 1.3 前端防 OOM 高清头像组件（`app/.../ui/CharacterAvatar.kt`）
- 进程内有界 `LruCache<String, Bitmap>`（上限 16 MiB，key = `characterId:revision:hasAvatar:targetPx`）；
- `Dispatchers.IO` 异步读 `characterFacade.getAvatarBytes(id)`，用 `BitmapFactory.Options.inJustDecodeBounds` + `inSampleSize` 按目标尺寸采样解码（列表约 200–320px，点击高清灯箱约 1440px），任何异常或空数据平滑回退暖纸细线首字徽标；支持 `CharacterAvatarCache.invalidate(characterId)` 在换头像后立即刷新。

---

## 2. 底部 3 Tab + 全屏沉浸对话页路由（`StminiNavGraph.kt`，已修 6.3 #3 硬阻断）

- **底部精简 3 Tab**（仅在 3 个顶层路由显示底栏）：
  1. `chats`（**聊天**：近期对话列表）
  2. `resources`（**资源**：默认落到「角色与群聊」，内含抽屉与全部资产）
  3. `settings`（**设置**：BASS 式 0 级清爽目录页）
- **独立全屏路由（自动隐藏底栏）**：
  - `chat/{chatId}` → `ChatRoomScreen`（**以路由参数 `chatId` 为唯一会话真源**）
  - `settings/ai`、`settings/imagegen`、`settings/speech`、`settings/backup`、`settings/appearance`
  - 既有全部 9 条编辑器路由完整保留（`editor/character/{id}`、`editor/character/{id}/worldbook`、`editor/character/{id}/regex`、`editor/group/{id}`、`editor/worldbook/{id}`、`editor/preset/{id}`、`editor/regex/{id}`、`editor/persona/{id}`、`editor/quickreply/{id}`）。

---

## 3. BASS 设计理念的「对话列表 → 全屏沉浸续聊页」（`feature/chat/`）

### 3.1 `ChatsListScreen.kt`（Tab 0：正在进行的对话列表）
- 顶栏 `EditorialHeader("聊天", kicker = "CONVERSATIONS")` + 右侧「发起新对话（选角色/群聊弹窗）」与「导入角色卡」按钮 + 轻量搜索框；
- 列表直接消费 `chatFacade.sessions`（`JvmChatRepository` 已全量加载并按 `updatedAtEpochMs` 倒序排列），每行显示：**52dp 高清角色头像** + 会话标题 + 角色/群聊名 + `lastMessagePreview`（空则显示“点击开始对话”）+ 消息数 + 相对时间 + 右侧操作菜单（新开一段对话、删除会话[轻量 `ConfirmDeleteDialog`]）；
- 点击整行 → 直接 `navController.navigate("chat/${session.id.value}")` 无缝续聊！（不新增未读/置顶/静音无支撑数据模型）。

### 3.2 顺滑“接续对话”辅助（不破坏 `CharactersViewModel.openCharacter` 既有契约）
- 保留 `CharactersViewModel.openCharacter(id)` 原签名与新建语义；新增 `openOrResumeCharacter(id)` / `openOrResumeGroup(id)`（因 `JvmChatRepository` 全量维护 `chatFacade.sessions.value`，直接取匹配该 `characterId`/`groupId` 且 `updatedAtEpochMs` 最大的会话；存在则直接导航 `chat/{latest.id}` 续聊，不存在才创建新会话并进入）。
- 角色卡片菜单、角色编辑页与对话页顶栏均提供明确的「新开一段对话」和「历史会话列表（切换/删除）」。

### 3.3 `ChatRoomScreen`（升级 `ChatScreen.kt`，严格绑定路由 `chatId`）
- **以路由参数 `chatId` 为唯一真源**：`LaunchedEffect(chatId)` 立即调用 `vm.switchChat(chatId)`（停止旧朗读、必要时重建 WebView 宿主、`openSession(chatId)`）；仅在 `active?.summary?.id == chatId` 时渲染消息与自动提交 HTML 卡片，防止切换瞬间错会话/宿主串线；完整保留 `DisposableEffect` attach/detach WebView 宿主与停止朗读；
- **清爽顶栏**：返回按钮 + **36dp 高清角色头像** + 标题/副标题（点顶栏弹出快速菜单：编辑角色卡、切换该角色历史会话、新开对话、绑定当前会话人设/世界书）+ 右侧「**聊天内搜索**」「变量」「更多（群聊下一轮、预览 Prompt、蒸馏记忆、重建宿主）」；
- **聊天内消息搜索与跳转（吸收 BASS `chat_page.dart` 核心体验）**：顶栏点击搜索展开轻巧搜索条，即时匹配当前聊天楼层，显示 `当前第 X / 共 Y 条` 与 `↑`/`↓` 按钮，调用 `listState.animateScrollToItem` 跳转并高亮命中楼层；
- **纯净阅读流与收敛操作栏**：保留无气泡 Serif 正文 + Markdown + 思维链折叠 + 自动社区 HTML 卡片 + 按 `swipeIndex` 绑定的柏宝绘楼层图与灯箱 + 右侧沉底用户气泡；**仅最后一条消息默认展示克制操作行**，历史楼层默认隐藏操作行、**轻点消息正文即展开/收起完整操作行**（复制、编辑、重生成、Swipe 切换与 `deleteSwipe`、朗读、分支、楼层变量、手动配图、删除）；
- **自动滚底、回底按钮与草稿记忆**：进入会话自动滚到最新消息，上翻历史时右下角出现极简 `↓` 回底圆钮；进程内 `ChatDraftStore` 按 `chatId` 自动记忆和恢复未发草稿；
- **BASS `InputBar` 状态机**：有文字或附件 → 近黑实心「发送」；正在生成且空输入 → 「停止生成」；空闲且空输入 → 柔和细线「继续生成 / 群聊下一轮」圆钮（一键续写）。

---

## 4. 「资源」页重构：角色居中 + 抽屉分组 + 高清头像（`feature/resources/ResourcesScreen.kt`）

- 将原 `CharactersScreen` 能力融合为「资源」默认首屏（保留 `CharactersScreen.kt` 公开符号或转发，避免破坏任何引用）：
  - **角色列表高清头像**：左侧 `56dp × 68dp` 圆角高清角色头像（`ContentScale.Crop`，点击头像弹窗看高清原图 + 更换头像按钮；点击整行**续聊或首聊**；右侧「编辑」「新开」「导出」「删除」）；
  - **`CharacterEditorScreen.kt`**：顶部加入高清头像卡片 + 「相册更换头像（SAF）」「恢复默认头像」按钮，直通该角色的内置世界书、内置正则与绑定独立世界书。
- **两层心智分组 + 左上角分类抽屉**：
  - 使用 `ModalNavigationDrawer`（点击顶栏左侧抽屉按钮或手势滑出），同时顶部保留精简横向快捷切换条；
  - 严格顺序与分组（每个入口全部对接 STmini 既有完整实现，零空入口）：
    - **核心角色与设定**：`角色与群聊` → `人设` → `世界书` → `记忆（BASS，对接既有 MemoryCenterSection）` → `柏宝绘`
    - **全局工具配置**：`预设` → `正则` → `快捷回复` → `扩展与脚本`

---

## 5. 「设置」页重构：BASS `0 级目录 → 1 级专属子页 → 2 级平滑折叠`（`feature/settings/`）

- **0 级主屏（`SettingsScreen.kt`）**：仅展示 3 组暖纸白底 `r18` `SettingsGroupCard` 入口行（标题 + 实时动态摘要 + `>`）：
  - 核心能力：`AI 连接与模型池`（`settings/ai`）、`柏宝绘出图渠道`（`settings/imagegen`）、`语音朗读（TTS）`（`settings/speech`）
  - 数据管理：`整库无损备份与恢复`（`settings/backup`）
  - 显示偏好：`外观与排版`（`settings/appearance`）
- **1 级专属子页 + 2 级 `AnimatedVisibility` 平滑折叠**：保留 P7 全部设置功能零丢失，仅按 1 级日常高频 / 2 级折叠高玩重新分层（不增加任何多余校验、审批或安全拦截）：
  - `settings/ai`：双页签「连接与厂商」/「模型池与向量」+ 2 级折叠（7 项采样、路由超时、Headers、models.dev、路由预览、4 步诊断、请求日志与清空）；
  - `settings/imagegen`：1 级（后端切换、当前生效方案/服务器置首、自动规划与生图、显示尺寸与沉浸、接入点与方案清单）+ 2 级折叠（规划副渠道 `PoolEntryId`、自定义规划提示词、JPG 转存、每轮张数、NAI 高级参数与 Vibe/精准参考、ComfyUI 自定义工作流 JSON 与 `/object_info`）；
  - `settings/speech`、`settings/backup`、`settings/appearance` 各自成独立清爽子页（带返回栏）。

---

## 6. 完工验收门禁

```powershell
.\gradlew.bat :core-model:test :core-storage:test :core-llm:test :core-engine:test :core-runtime:test :app:testDebugUnitTest :app:assembleDebug --no-daemon
git diff --check
```
- 全部 66 套既有测试 + 新增头像/摘要纯 JVM 测试 100% 通过，`:app:assembleDebug` 零报错；
- 本地创建 1 个干净 commit（**不要 `git push`**）；
- 安装 `app-debug.apk` 到小米 6X（`20435c17`）并启动核验零崩溃。
