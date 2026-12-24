# Phase 7.6 冻结施工方案（已吸收 6.3 单次前置审核全部 6 项硬阻断与原版对齐修正）

> **适用仓库**：`D:\STmini\stmini_android`（基准提交 `fea56c2`）  
> **前置审核记录**：已由 `gpt-6.3-astra (high)` 完成唯一一次只读核验（`0f89c92f`），6 项真实硬阻断 + SillyTavern/BASS/酒馆助手/小白X 核心高频缺口 + 砍简项已全部吸收进本冻结方案，直接按 2 个切片交由 **氦（Gemini Helium High）** 施工。  
> **视觉与架构底线**：暖象牙纸编辑风格（零 Claude 商标/Logo/星芒），不新增 Gradle 依赖，严守 6 模块拓扑，保留 4 个既有 ViewModel 公开签名及全部 69 套既有测试零删除。

---

## 切片 1：后端真实生效链路补齐（彻底杜绝假开关）

### 1.1 纯 Kotlin 对话与生成偏好模型（`:core-model`）
- 新增 `core-model/src/main/kotlin/com/stmini/core/model/ChatGenPreferences.kt`（纯 Kotlin `data class`，零 Android/File 依赖）：
  ```kotlin
  data class ChatGenPreferences(
      val streamEnabled: Boolean = true,
      val maxContextTokens: Int = 8192,
      val defaultMaxResponseTokens: Int? = null,
      val defaultTemperature: Double? = null,
      val defaultTopP: Double? = null,
      val defaultTopK: Int? = null,
      val defaultPresencePenalty: Double? = null,
      val defaultFrequencyPenalty: Double? = null,
      val worldInfoScanDepth: Int = 4,
      val worldInfoTokenBudget: Int = 2048,
      val worldInfoRecursive: Boolean = true,
      val worldInfoCaseSensitive: Boolean = false,
      val worldInfoMatchWholeWords: Boolean = false,
      val worldInfoMaxRecursionSteps: Int = 4,
      val collapseThinkingByDefault: Boolean = true,
      val autoScrollOnSend: Boolean = true,
      val enterToSend: Boolean = false,
      val defaultGroupStrategy: GroupActivationStrategy = GroupActivationStrategy.NATURAL,
  )
  ```
- `PlanResolveRequest`（`core-model/LlmModels.kt`）末尾追加向后兼容默认参数：`val globalDefaultSampling: SamplingConfig? = null`。

### 1.2 三级采样合并 + 流式/上下文 + 世界书真实生效（`:core-llm` & `:core-engine`）
- **`ModelConfigResolverImpl.kt`**：采样逐字段合并优先级：**预设显式值 > 池节点显式值 > `request.globalDefaultSampling` > 协议默认**（绝不覆盖预设/节点显式值）。
- **`ChatFacadeImpl.kt`**（构造器末尾追加向后兼容默认参数 `preferencesProvider: () -> ChatGenPreferences = { ChatGenPreferences() }`，保证 `FacadeImplementationsTest` 等 19 处构造零破坏）：
  - 从 `activePreset().raw` 提取显式采样值（`temperature`、`top_p`、`top_k`、`openai_max_tokens`、`presence_penalty`、`frequency_penalty`）传给 `presetSamplingOverride`，并从 `prefs` 构造 `globalDefaultSampling` 传入 `PlanResolveRequest`；
  - 将 `prefs.streamEnabled` 传入 `LlmRequest(..., stream = prefs.streamEnabled)`；
  - 将 `prefs.maxContextTokens` 与最终有效最大回复长度传入 `PromptManager.assemble(preset, inputs, maxContext = prefs.maxContextTokens, maxResponse = effectiveMaxResponse)`（预览与实际生成共用同一计算）；
  - **修世界书顶层扫描参数覆盖 Bug（6.3 #2）**：各世界书顶层布尔配置（`recursive_scanning`、`case_sensitive`、`match_whole_words`）用可空 `Boolean?` 区分「未指定」与「显式关闭」，仅未指定时回退到 `prefs.worldInfo*`；当 `draft` 为空字符串时不追加到 `scanChat`，避免空串占掉一个扫描楼层；若开启酒馆助手「强制推荐世界书设置（`thForceRecommendedWb`）」，显式固定为 `recursive = true`、`scanDepth = max(depth, 4)`、`maxRecursionSteps = max(steps, 4)`。

### 1.3 AI 网关、日志、超时、清除覆盖密钥与服务商模型持久化（`:core-llm` & `:app`）
- **`PersistentAiConfigRepository.kt`**（修 6.3 #5）：`savePoolEntry` 收到 `SecretUpdate.Clear` 时同步将 `overrideSecretRef` 置为 `null`（并 `hasOverrideApiKey = false`），确保回退服务商主密钥！
- **`OkHttpLlmClient.kt`**（修 6.3 #5/#6）：
  - 每次请求按 `aiConfigRepository.routingConfig.value` 的 `connectTimeoutMs` / `readTimeoutMs` 动态构建轻量子 client（`client.newBuilder()...build()` 共享连接池）；
  - `fetchModels` 与 `runDiagnostics` 均切至 `Dispatchers.IO` 执行，非法 URL 捕获为 `DomainError.Validation` 不抛未捕获异常；
  - 新增可选 `requestLogRepository: RequestLogRepository? = null` 与 `recordRequestsProvider: () -> Boolean = { true }`，在 `StminiAppContainer` 中接入聊天 `OkHttpLlmClient`，真正记录聊天请求到请求日志！
- **服务商已拉取模型持久化**：在 `StminiAppContainer` 提供轻量 `AtomicJsonFile(filesDir/provider-models.json)` 缓存各 `ProviderId` 拉取到的 `RemoteModelInfo` 列表（`providerModels: StateFlow<Map<ProviderId, List<RemoteModelInfo>>>` + `fetchAndCacheModels(providerId)`），避免每次进服务商编辑页都要重新拉取。

### 1.4 消息 `isHidden` 持久化 + 扩展设置原子写与真实消费 + 字体 BlobStore 备份（`:core-storage`、`:core-runtime`、`:app`）
- **`JvmGroupChatSettingsRepositories.kt`**（修 6.3 #3）：`ChatMessage` 编码/解码补齐 `isHidden` 字段往返持久化，确保冷重启后「忽略隐藏楼层」真实有效。
- **`ExtensionFacadeImpl.kt`**（修 6.3 #6）：`updateSettings` 先 `persistence?.save(...)` 成功后再更新内存 `settings` / `settingsRevision` 并发布 `StateFlow`，写入失败绝不污染内存状态。
- **`StminiAppContainer.kt`**（修 6.3 #3/#4/#6）：
  - 容器直接持有 `chatGenPreferences: StateFlow<ChatGenPreferences>`（持久化 `filesDir/chat-gen-prefs.json`）与 `displayPreferences: StateFlow<DisplayPreferences>`（持久化 `filesDir/display-prefs.json`），不再另建易失步的全局 Compose 可变单例；两者均注册进 `backupService.configFiles` 且在 `backupService.onRestored` 中自动重载！
  - **自定义字体本体存入 `RecoverableBlobStore`（键 `"custom_font:<fontId>"`）**：导入 SAF 字体先写临时缓存校验 `Typeface.createFromFile` 成功（单文件上限 32 MiB）再写入 `blobStore` 并在 `displayPreferences.importedFonts` 记录元数据；读取时按需释放到 `cacheDir/fonts/` 缓存加载，异常自动回退系统字体；删字体同步删 `blobStore` 键；**天然 100% 纳入 P6B 整库流式备份与恢复！**
  - **动态扩展开关真实消费**：`webViewBridge` 分发时实时读取 `extensionFacade.runtimeState.value.settings`：
    - `tavernHelperEnabled == false` 拒绝 `tavern.*`（返回 `extension_disabled`）；
    - `mvuEnabled == false` 拒绝 `tavern.mvu.*`；
    - `xiaobaiEnabled == false` 拒绝 `xiaobai.*` 和 `xiaobaix.*`；
    - `xiaobaiVariablesVersion` 支持已真实实现的 **`2.0 (state2)` / `3.0 (state3)`**，调用 `xiaobai.state.get/set` 未显式指定 `namespace` 时默认读写对应版本命名空间！
  - `FloorWindowPolicy` 活跃上限参数保持在 `1..10` 合法区间（不把 `0` 直接传入 `FloorWindowPolicy` 抛异常）；`renderDepth = 0` 表示不限制可展开楼层范围、仅保留单活跃宿主按当前选中/最新楼层安全挂载。

---

## 切片 2：全界面产品级中文化去调试 + 聊天头像 + BASS 风格 AI 池 + 1:1 设置与自定义字体

### 2.1 全面中文化 + 调试隔离 + 聊天高清头像
- **全仓 UI 中文化**：清扫 `app/.../feature/**` 与 `ui/` 全部面向用户的英文眉标（删 `CONVERSATIONS`/`CORE CAPABILITY` 等）、代码字段名括号（删 `(name)`/`(first_mes)`/`temperature`/`top_p`/`findRegex`/`placement` 等）与英文枚举（群聊策略、厂商协议、画幅、卡片状态全改自然中文；保留模型 ID、服务商名与必要专有缩写如 `NAI`/`ComfyUI`/`MVU`/`PDF`）。
- **调试噪音彻底收口**：普通聊天顶栏默认隐藏「变量」（仅在小白X开启「聊天顶栏显示变量入口」时显现）；聊天更多菜单与卡片顶栏默认隐藏「提示词查看 / 源码 / 重建宿主」（仅在「设置 → 开发者与调试工具」开启开发者模式时显现）；资源页「扩展与脚本」只留「脚本管理」与「变量管理」，其余开发项收口进「开发者与调试工具」。
- **聊天高清头像**：`ChatTopBar` 左侧头像升级为 **`42.dp`**；`ChatMessageList` 每条 AI/角色回复顶部名字左侧配 **`28.dp` 高清角色头像**（单聊取会话角色，群聊按 `speakerCharacterId` 复用 `CharacterAvatar` 缓存，不重复解码原图）。

### 2.2 BASS 1:1 风格「AI 连接与模型池」（`settings/ai` + `settings/ai/provider/{providerId}`）
- `SettingsAiScreen`（双页签，参考 BASS `AiSettingsPage`）：
  - **页签 0「模型池」**：粘性会话开关、池节点列表与编辑弹窗（优先级、权重、启用、独立覆盖密钥[支持清除并正确回退主密钥]、看图/PDF、按协议生效的中文采样参数）、`+ 添加模型到池`（选服务商 → 拉取/搜索远端模型点选或手填）、向量模型选择、2 级折叠「网络超时与故障转移」（中文标明「最大总尝试次数」与冷却时间）。
  - **页签 1「服务商」**：服务商列表（协议中文、密钥状态、已拉取/入池模型数）+ `+ 新增服务商`（BASS 同款模板选单：OpenAI / DeepSeek / OpenRouter / Anthropic / Gemini / Ollama 本地 / LM Studio 本地 / 自定义，点选即创建并跳入专属编辑页）。
- `SettingsAiProviderEditorScreen`（`settings/ai/provider/{providerId}`，参考 BASS `ProviderEditorPage`）：
  - 按 `providerId` 精确保存（绝不复用 `firstOrNull` 旧函数），拉取模型/测试连接前先自动保存当前编辑的地址与密钥；
  - 支持选择 OpenAI 兼容传输模式（`标准对话接口 / Responses 接口`）；
  - 一键「拉取远端模型列表」（持久化展示）+ 搜索过滤 + 每条模型旁一键「加入池 / 移出池」（按 `(providerId, modelId)` 去重，删用真实 `PoolEntryId`）+ 手动加模型；
  - 一键「测试连接」（四步中文诊断）；
  - 2 级折叠「自定义请求头」与「删除此服务商」（确认成功后退出编辑页，并同步清理关联向量模型选择与模型缓存）。

### 2.3 1:1 真实设置页群（`SettingsScreen.kt` 0 级 9 入口 → 1 级专属页 → 2 级平滑折叠）
1. **`settings/ai`**：AI 连接与模型池（BASS 同款）
2. **`settings/chat_gen`**：对话与生成设置（流式输出开关、最大上下文长度、默认最大回复长度[留空跟随模型/协议默认]、默认温度/Top-P/Top-K/话题新颖度/重复抑制、世界书全局默认扫描深度/预算/递归/最大递归步数/区分大小写/全词匹配、默认折叠思考过程、发送自动滚底、回车发送、群聊默认策略）
3. **`settings/speech`**：语音朗读（全中文）
4. **`settings/imagegen`**：柏宝绘出图（全中文）
5. **`settings/tavern_helper`**：酒馆助手（启用前端渲染器、可渲染楼层深度[`0` = 全部]、忽略隐藏楼层、代码块折叠模式[`仅前端` / `全部` / `禁用`，关渲染器时原文仍可读]、卡片最大高度、2 级折叠：酒馆助手桥接开关、MVU 协议开关、强制推荐世界书设置 + 直达脚本管理/变量管理）
6. **`settings/xiaobaix`**：小白X（总开关、代码块渲染开关、最大渲染楼层数、沉浸窄边框布局、变量核心开关、变量版本 `2.0 (state2)` / `3.0 (state3)`、聊天顶栏变量快捷入口开关、聊天请求记录开关、2 级折叠：`state2/state3` 查看清理与一键恢复默认开关）
7. **`settings/appearance`**：外观、显示大小、字号与自定义字体（置顶实时阅读预览卡、主题跟随/暖纸浅色/暖炭深色、全局显示大小 `0.85x–1.20x` [`LocalDensity` + WebView 高度按系统密度/Compose 密度精确换算防裁切！]、正文字号 `13sp–24sp`、行距 `1.3x–2.0x`、界面字号缩放 `0.9x–1.2x`、SAF 导入 `.ttf`/`.otf` 存入 `BlobStore` + 分别指定对话阅读字体与界面字体 + 删除回退 + 恢复默认）
8. **`settings/backup`**：整库无损备份与恢复（自动含自定义字体与全部偏好）
9. **`settings/developer`**：开发者与调试工具（开发者模式开关、提示词查看器、AI 请求日志与诊断、模型目录刷新、路由预览、渲染宿主状态与重建、STscript 命令行、全作用域底层变量树检查器）

---

## 完工验收门禁
1. `.\gradlew.bat :core-model:test :core-storage:test :core-llm:test :core-engine:test :core-runtime:test :app:testDebugUnitTest :app:assembleDebug --no-daemon` 与 `git diff --check` 全绿零警告；
2. 补纯 JVM 单测覆盖：三级采样合并（预设 > 节点 > 全局默认）、世界书显式关闭不被覆盖与空草稿不占深度、`isHidden` 持久化往返、清除池覆盖密钥回退主密钥、自定义字体 `BlobStore` 备份恢复；
3. 本地创建 1 个干净 commit（**不要 `git push`**），装包推到小米 6X（`20435c17`）验证冷启动零崩溃、无 ART JIT 超限日志。
