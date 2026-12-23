# STmini Android · 瘦身根治 + 全量高频编辑器 + 高效压缩整库备份总方案（v1.1 · 已单次审核并开工）

- **基线**：`D:\STmini\stmini_android` `origin/main @ 69b7344`（Phase 1 + 2 + 3A + 4 + 5A.1 全绿基线；已彻底回退并放弃原 5A.2 过度防御提交，已停止柏宝绘）
- **参考源**：`D:\codex\BASS`（`lib/data/ai_config.dart`、`lib/data/speech_config.dart`、`lib/data/persona/tavern_card.dart`、`lib/data/backup/backup_archive.dart`、`lib/data/backup/backup.dart`）、`D:\STmini\docs_archive\stmini_dart_docs\ui_inventory\`
- **预算与审批铁律**：
  1. **只给 6.3（`high`）前置审核一次，协调者独立过筛后直接开工**（绝不拉锯多轮二审三审）；
  2. **零追加原则**：严禁追加酒馆原版、酒馆助手、小白X 本身没有的安全防御与复杂机制；
  3. **宪章三条根本铁律**：① 第一性原则修 Bug（根治整组，不打补丁）；② 审核覆盖三大维度（代码真缺陷 / 第一性原则合理性 / 达成产品目标）；③ 纯 JVM 秒级契约+反例测试，UI 不写脆弱模拟测试、走真机 `20435c17` 验证；
  4. **审校裁决三条纪律**：抓大放小（分清幻想防御与真问题）、协调者绝不无脑全盘接受 6.3 要求、模糊疑点静态无明显异常一律进 TODO 待真机/动态测试；
  5. **6 模块拓扑红线不变**：`:core-storage`、`:core-llm`、`:core-engine`、`:core-runtime` 仅依赖 `:core-model`（相互零依赖）；`:core-model` 与 `:core-runtime` 0 Android / 0 `File`/`Path` 依赖。

---

## 一、Batch 1（首批）：彻底拆除沙箱与加密黑洞 + 根治 3 个真实数据硬伤

### 1. 完全移除 WebView 沙箱、外链封锁、审批弹窗与 `SAFE_READ_ONLY_CAPABILITIES` 只读锁
- **删除/剥离**：
  - 删除 `WebViewOriginPolicy.kt` 的三源隔离（Host/Vendor/Card）与严苛逐指令 CSP 封锁；
  - 删除 `WebViewRequestInterceptor.kt` 的外链拦截代理与 `WebViewExternalResources.kt`（公网 DNS 钉扎、重定向阻断、ES Module CORS 刻意阻断、SVG 拦截）；卡片外链资源直接走 Chromium 原生加载；
  - 删除 `iframe sandbox="allow-scripts"`、opaque origin `"null"` 校验、令牌轮换 `tokenGeneration` 与复杂 `MessagePort` 认证握手；
  - 删除 `StminiAppContainer` 的 `SAFE_READ_ONLY_CAPABILITIES` 只读能力锁、`WebViewBridgeImpl` 的运行期审批单创建与未授权拒绝逻辑、`StscriptPermissionScanner` / `SlashCommandPort` 对社区卡正常 STscript 命令的分类拒绝（仅保留永久排除功能本身不存在）；
  - 删除 `ChatScreen` 的扩展权限审批弹窗与 `ResourcesScreen` 的“扩展与沙箱诊断”外链拦截开关；
- **替换为极简稳定宿主链路（仅留防爆、防 OOM、防泄漏、不串话）**：
  - 同步改造 `StminiAppContainer`、`WebViewBridgeImpl`、`StminiWebViewHost`、`NativeFrameSession`、`WebViewBootstrapBuilder`：WebView 宿主统一在单源本地 `https://appassets.androidplatform.net/`（经 `WebViewAssetLoader` 提供内置 vendor 库）承载无 `sandbox` 属性的卡片 iframe（或直嵌卡片 HTML），去掉 `origin === "null"` 校验、`tokenGeneration` 握手与复杂认证套壳，使用简洁 JS Bridge（`@JavascriptInterface` 或统一 `window.postMessage` 按 `floorId` / `chatId` 路由），所有已注册的 `tavern.*` / `xiaobai.*` 读写与 `triggerSlash` 调用直接可达；向卡片注入 `TavernHelper`、`triggerSlash`/`STscript`、`XiaobaiX`、`eventOn`/`eventOff`；
  - **严格保留的防爆与 OOM 机制**：
    1. `FloorWindowPolicy`：仅保留最近 N 层（默认 5 层）活跃卡片，超出自动卸载回收防 OOM；
    2. `WebView.destroy()` 退出释放、`onRenderProcessGone` 渲染进程崩溃自动重建、`BlobUrlRegistry` 自动 `revokeObjectURL`；
    3. `HeightReportTracker`：65ms 节流 + 最大高度钳制（防坏卡死循环撑爆 Compose 布局）；
    4. 切换聊天时清空旧聊天卡片并按绑定 `chatId` 校验，不跨聊天重放。

### 2. 彻底去除 API Key 加密与重型跨存储崩溃事务状态机（1:1 学 BASS，不做旧加密迁移）
- **删除**：
  - 删除 `AndroidKeystoreSecretStore.kt`、`InMemoryTransactionalBackupStore.kt`、`TransactionalSecretBackupStore` 接口；
  - 删除 `PersistentAiConfigRepository.kt` 与 `PersistentSpeechConfigRepository.kt` 中 600+ 行的 `PENDING`/`COMMITTED`/`ORPHANED` 跨存储崩溃事务日志与双加密备份逻辑；
  - 删除 `AppBootstrapHolder.kt` 因 Keystore/journal 校验失败锁死全 App 启动的 fail-closed 拦截；
  - 本项目尚未公开发布（0 线上用户），**不做旧 Keystore 加密文件迁移**，直接清理干净。
- **替换为 BASS 风格极简持久化**：
  - `AtomicJsonFile` 工具（写 `.tmp` → flush → 原子 `rename` 覆盖）；
  - `PlainFileSecretStore`（实现 `SecretStore`，应用私有目录单 JSON 文件直接持久化明文 Key，零加密、零别名轮换、零跨存储回滚；并直接提供 `exportAll(): Map<String, String>` / `importAll(entries, overwrite)` 供 Batch 2 整库备份无缝导出与恢复 AI/Speech 全部密钥）；
  - `PersistentAiConfigRepository` 与 `PersistentSpeechConfigRepository` 瘦身为简洁 JSON 文件读写（解析损坏时记录错误并回退默认配置，绝不锁死 App 启动）；
  - 保留 `RequestLog` 与错误文案的 Key 脱敏（对齐 BASS `RequestLog(secrets: () => allSecrets)`）。

### 3. 按第一性原则根治 3 个已查证的真实数据硬伤
1. **`TavernChatMessageService` & `MvuService` 彻底无状态化（根除跨聊天串话）**：
   - 移除 `TavernChatMessageService` 构造期固化的 `chatId`，所有读写方法显式传入 `chatId: ChatId`；
   - `MvuService` 回归真单例，所有操作显式传入 `chatId: ChatId`（事件监听器永久有效，无状态残留）；
   - 彻底删除 `StminiAppContainer` 的 `runtimeChatId` / `"chat-default"` 兜底。
2. **扩展变量、脚本树、小白X 文档与扩展设置接入磁盘持久化（根除杀后台重启清零）**：
   - 遵守 6 模块拓扑红线：在 `:core-model` 定义轻量的持久化回调/端口（如 `RuntimeStatePersistencePort`：`suspend fun load(key: String): ByteArray?` / `suspend fun save(key: String, bytes: ByteArray)`），由 `:core-storage` 基于 `RecoverableBlobStore` 提供实现并注入 `:core-runtime` 的 `ScopedVariableRepositoryImpl`、`ExtensionDocumentStoreImpl` 与 `ExtensionFacadeImpl`（或由 `:core-storage` 提供对应持久化仓库实现）；
   - 写入即落盘、启动自动重载，确保杀后台重启后全局/角色/聊天变量、酒馆助手脚本树、小白X 状态文档、扩展设置 100% 保留。
3. **`JvmChatRepository.persist()` 改为单聊增量原子提交（根除全库写放大炸弹）**：
   - 修改 `core-storage/.../JvmGroupChatSettingsRepositories.kt` 中 `JvmChatRepository.persist(...)`：不再遍历 `next.values.forEach` 重写全库所有聊天；
   - 仅将本次新增/修改的单个 `chatId` 的 `BlobBatchOperation.put(chatKey(changedId), encodeChat(record))`（或删除的 `BlobBatchOperation.delete(chatKey(deletedId))`）与更新后的 `manifest`（`BlobBatchOperation.put(KEY, manifest)`）**同批提交给 `store.commitBatch(operations)`（事务内走 `transactionRunner.stage`）**，既彻底消除 O(N_chats × N_messages) 全库重写，又保持单聊与 manifest 的原子一致性。

---

## 二、Batch 2（第二批）：全量日常高频编辑器与完整界面一次性补全 + 高效压缩整库无损备份/恢复

> **产品硬要求**：所有日常高频编辑页面与交互入口**必须全部补齐（必需有）**，彻底告别“只能新建/改名、点不进去编辑内容”的半成品调试壳子；UI 同步按 Material 3 + BASS 简洁深浅色风格一次成型（补齐底栏图标、聊天气泡、Markdown 与思维链折叠、卡片自动嵌入），不搞二次精装返工。

### 1. 敲定高效压缩整库无损备份 / 恢复基线（1:1 借鉴 BASS `backup_archive.dart`）
- **归档格式与真正流式通路**：标准 `.zip` 容器（推荐后缀 `.stmini.zip`），基于磁盘文件/流式通道与 JDK `ZipOutputStream` / `ZipInputStream` 直接对接 Android SAF `Uri`（**绝不把大备份或大附件一次性 `readAll()` 进内存 ByteArray 防 OOM**）；
  - 为 `RecoverableBlobStore` 补齐按 key 流式读取/枚举能力（或直接暴露底层文件流式复制），`ZipEntry.STORED` 写入前通过 64 KiB 固定缓冲流式扫一遍计算 `size`、`crc32` 与 `sha256`，再流式拷入 `ZipOutputStream`，零整包驻留内存；
  - `secrets.json` 通过 `PlainFileSecretStore.exportAll()` / `importAll(...)` 全量导出与导入 AI Provider / Pool Override / Speech 全部密钥（仅在用户勾选“包含 API Key”时写入，日志继续脱敏，未纳入密钥在 `BackupReport` 中明确说明）；
- **分类型高效压缩策略（压缩率与速度最优平衡）**：
  - **高压缩文本段（`ZipEntry.DEFLATED`, level 6）**：`manifest.json`、角色卡 JSON、世界书 JSON、预设 JSON、正则 JSON、快捷回复 JSON、Persona JSON、群聊 JSON、逐条聊天 `chats/<safeId>.jsonl`、BASS 长期记忆、扩展变量与文档、AI/Speech/App 设置、`secrets.json`（仅用户勾选“包含 API Key”时写入）；文本 JSON/JSONL 实测可压缩 70%～85%；
  - **已压缩二进制资产（`ZipEntry.STORED` 不重复压缩 + `sha256` 内容去重）**：角色卡原始容器（PNG/CharX/BYAF 原始字节）与聊天图片/PDF 媒体附件存于 `blobs/<sha256前16位>_<safeName>`，按 `sha256` 去重（同图只存一份）、不重复压缩（零二次损耗、省手机 CPU/发热）；
- **完整性与防爆基线**：
  - `manifest.json` 记录 `kind = "stmini.backup"`、`version = 1`、`exportedAtEpochMs`、每段与每个 blob 的 `sha256` 与 `size`；
  - 解压仅守防爆上限（总解压上限 `512 MiB`、最大条目 `10,000`、禁止 `..`/绝对路径 ZIP Slip）；
  - **两阶段恢复**：先流式校验清单与全部引用资产完整可读，再按用户所选模式（**「覆盖恢复」** 或 **「合并恢复（已有 ID 保留不覆盖）」**）写入各仓库并刷新内存状态，输出清晰 `BackupReport`（恢复数量统计 + 任何 warning，绝不静默吞数据）；
  - 在 `SettingsScreen` 顶部显眼位置提供「整库备份导出（含是否导出 Key 开关）」与「整库备份恢复（覆盖/合并模式选择）」入口。

### 2. 一次性补全全部日常高频编辑器与完整界面（必需有）
1. **角色卡管理与完整编辑器（`CharactersScreen` + `CharacterEditorScreen`）**：
   - 列表支持搜索、导入（PNG/CharX/BYAF/JSON）、导出、开聊、删除、新建角色、新建群聊、点击进入**完整角色卡编辑页**；
   - **完整编辑页字段**：名称、描述（Description）、性格（Personality）、场景（Scenario）、首条消息（First Message）、备选开场白（Alternate Greetings 增删改）、示例对话（Mes Example）、系统提示（System Prompt）、Post-History Instructions、作者备注（Creator Notes）、标签（Tags）、以及查看/绑定/跳转编辑卡内世界书。
2. **世界书管理与条目完整编辑器（`WorldbookEditorScreen`）**：
   - 书籍全局扫描设置（扫描深度、预算比例/上限、递归扫描与步数、区分大小写、全词匹配、插入策略）；
   - 条目列表（搜索、排序、新建条目、启用开关、删除条目）；
   - **单条目完整表单**：标题/Memo、正文内容、主关键词、次关键词、次关键词逻辑（AND ANY / AND ALL / NOT ANY / NOT ALL）、常驻（Constant）、选择性（Selective）、正则开关、注入位置（Before/After Char、In-Chat @ Depth 等）、深度（Depth）、角色（System/User/Assistant）、顺序（Order）、概率/Sticky/Cooldown。
3. **预设与 Prompt Manager 完整编辑器（`PresetEditorScreen`）**：
   - 编辑预设基础采样参数（Temperature、Top P、Top K、Max Tokens、Presence/Frequency Penalty、Stop Sequences）；
   - **Prompt Manager 列表**：全部 Prompt 条目展示（名称、角色、位置/深度、启用开关、上移/下移排序、新建、删除、点击编辑完整 Prompt 正文与角色/深度/注入位置）；
   - Utility Prompts（New chat / Continue nudge / Impersonation / Group nudge）编辑区。
4. **正则脚本完整编辑器（`RegexEditorDialog/Screen`，彻底取代只能改名）**：
   - 名称、查找正则 `findRegex`、替换文本 `replaceString`、Trim Strings、生效位置多选（User Input / AI Output / Slash Command / World Info）、开关（仅影响显示 `markdownOnly`、仅影响提示词 `promptOnly`、编辑时运行 `runOnEdit`、禁用 `disabled`）、`minDepth`/`maxDepth`。
5. **Persona 完整编辑器（彻底取代只能改名）**：
   - 名称、人设正文描述（多行）、注入位置/深度、设为默认开关、绑定世界书选择。
6. **快捷回复集完整编辑器（`QuickReplyEditorScreen`）**：
   - 集合名称、快捷回复按钮列表增删改排序（按钮标题、执行的文本或 `/STscript` 命令、是否显示）、聊天输入栏上方快捷回复条展示并支持一键点击触发。
7. **BASS 长期记忆管理页（升级为可读可管 UI）**：
   - 记忆列表卡片展示（内容、重要性/类型、时间、删除/编辑）；
   - 记忆开关与召回参数调节、当前会话 Checkpoint 查看/清理、语义召回预览、一键蒸馏与压缩。
8. **聊天主界面升级（`ChatScreen`）**：
   - 消息流自动识别含 HTML/前端代码的楼层，在 `FloorWindowPolicy` 窗口内自动内嵌渲染卡片（无需用户每楼手动点“沙箱渲染”），并保留「查看源码 / 刷新卡片 / 收起」操作；
   - 气泡化布局 + Markdown 基础渲染 + 思维链折叠块 + 楼层常用操作表（朗读、编辑、重生成、Swipe 切换与总数显示、分支、删除、查看/编辑当前聊天变量）；
   - 输入栏上方可选展示激活的快捷回复按钮条、附件预览条、发送/停止/继续/冒充按钮。
9. **扩展管理面板（取代原沙箱诊断页）**：
   - **变量管理器**：按全局 / 当前角色 / 当前聊天分区查看、搜索、新增、编辑、删除变量（同步落盘）；
   - **酒馆助手脚本树管理**：查看全局/角色/预设脚本列表、启停开关、新增/编辑/删除 JS 脚本与按钮；
   - **STscript 调试台**保留。
10. **全局导航与统一清爽视觉**：
    - 4-Tab 底栏补齐正式 Material Icons（Chat / Characters / Resources / Settings），支持二级页面返回导航栈；
    - 统一 Material 3 + BASS 简洁配色与间距，支持浅色 / 深色 / 跟随系统。

---

## 三、Batch 3（收尾）：`arm64 Release` 混淆配置 + 真机（`20435c17`）大批量实测封包

1. `app/build.gradle.kts` 增加正式 `release` 构建类型（开启 `isMinifyEnabled = true`、`isShrinkResources = true`）+ `proguard-rules.pro`（保活 `kotlinx.serialization`、WebView `@JavascriptInterface`、OkHttp、Compose）；
2. 在 MI 6X（`20435c17`）安装正式 `arm64 Release APK` 跑动态实测：
   - 灌入多聊天、数千消息、世界书+记忆+外链社区卡，验证单聊落盘速度、内存峰值、无沙箱社区卡渲染与变量读写；
   - 验证杀后台冷启动后 API Key、聊天、变量、脚本树全部保留；
   - 验证整库高效压缩 ZIP 导出 → 清空/重装 → 一键导入恢复全库；
   - 连真实 AI API 验证长上下文注入与流式回复。

---

## 四、明确归入 TODO（模糊疑点，留待 Batch 3 真机与动态分析验证）
- [ ] `JvmChatRepository` 启动时全量加载所有聊天正文到内存的峰值内存（若真机数千消息出现明显内存压力再改为仅加载 summary + 按需懒加载 messages）；
- [ ] 多楼层复杂社区卡同时运行的真实内存峰值与默认窗口层数（5 层 vs 3 层）调优；
- [ ] 真实各大中转站/大模型在长上下文下的世界书+记忆+正则实际注入表现；
- [ ] 柏宝绘（画图子系统）暂缓，留待基础成品封包后按需重启。
