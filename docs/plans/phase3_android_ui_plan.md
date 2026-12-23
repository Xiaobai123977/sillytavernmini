# STmini Android · Phase 3A 设计方案（v3.1 — 极简真机调试壳子与平台持久化）

- **版本**：v3.1（完整闭环 `Astra-P3A-PlanRev` 全部三轮 P0/P1 修订 + 「新手 1 秒上手 / 高玩精细可控」分级设置原则）
- **基线**：`D:\STmini\stmini_android` `main @ 944bc7f8`（Phase 1 + Phase 2 全 9 批 `PASS`，392+ 测试全绿，0 Kotlin 编译警告）
- **定位**：先落地 **Phase 3A（真实平台持久化 + 极简 4-Tab 真机调试壳子）**，第一时间在真机跑通全链路；真机验收后再进入 **Phase 3B（完整 BASS 视觉精修与全量二/三级编辑器）**。
- **架构红线**：
  - 核心 4 模块（`:core-storage` / `:core-llm` / `:core-engine` / `:core-runtime`）继续严格只依赖 `:core-model`；`:core-runtime` 保持 **0 Android / WebView 依赖**。
  - Phase 3A 不修改 `:core-model` 冻结契约；所有 Android 平台适配与调试 UI 全部落在 `:app`。
  - 永久排除清单零触碰：电纸书、小白OS、小白助手 Agent、云端任务下载、酒馆助手在线更新/Developer Tab、旧 Text Completion 后端。

---

## 一、Batch 3A.1 · 平台持久化、异步启动、IO 线程边界与有界 SAF 适配

### 1. 异步启动与容器注入链路
- **禁止主线程阻塞恢复**：`StminiApplication.onCreate()` **严禁**同步构造磁盘仓库或调用 `recoverOnStartup()`，也**严禁** `runBlocking(Dispatchers.IO)` 阻塞主线程。
- 新增 `AppBootstrapHolder`（`StateFlow<AppBootstrapState>`：`Loading` / `Ready(container)` / `Failed(error: SafeBootstrapError)`）：
  - `StminiApplication.onCreate()` 仅在 `Application` 级 `CoroutineScope(SupervisorJob() + Dispatchers.IO)` 启动**唯一一次**后台初始化任务；`MainActivity` 重建时复用已有的 `Ready(container)`，绝不重复创建第二个 `StminiAppContainer`，`Failed` 状态也不会被新 Activity 自动清除（且 Application Scope 永不持有 `WebView`）；
  - 后台顺序执行：1) `AndroidKeystoreSecretStore.initialize()`（加载并校验密文，fail-closed）→ 2) `RecoverableBlobStore` 创建并执行 `recoverOnStartup()` → 3) 创建唯一的 `PersistentAiConfigRepository` 实例并执行 `recoverOnStartup()`（先恢复 pending AI 事务与孤儿备份清理，再决定可否清理旧 Keystore alias，还原敏感 Header 并重算 `hasApiKey`）→ 4) 将**同一个** `secretStore`、`blobStore` 与**已恢复完成的唯一 `aiConfigRepository` 实例**注入 `StminiAppContainer` 并发布 `Ready(container)`；
  - `AppBootstrapHolder` 发布 `Failed` 前统一经过 `SafeBootstrapError` 脱敏转换：剥离一切 `SecretMaterial` 原文、敏感 Header 值、完整文件系统路径、备份文件内容与 Cipher 原文，对外仅展示错误码、短诊断摘要与恢复建议；
  - `MainActivity` 订阅 `bootstrapState`：`Loading` 显示启动加载屏，`Failed` 显示脱敏后的不可静默覆盖完整性错误页，`Ready` 后才挂载 `StminiNavGraph(container)` 与 WebView 宿主。
- **容器单实例注入（消除双实例分裂）**：
  - `StminiAppContainer` 构造函数直接接收：
    - `secretStoreOverride: SecretStore? = null`
    - `blobStoreOverride: RecoverableBlobStore? = null`
    - `aiConfigRepositoryOverride: AiConfigRepository? = null`
  - 当传入 `aiConfigRepositoryOverride` 时，容器直接使用该已完成恢复的唯一实例，不再二次初始化或重复读取快照；单测明确断言 `container.aiGatewayFacade.providers === repository.providers`，且 `AiGatewayFacade`、`ModelConfigResolver`、`LlmClient`、`EmbeddingClient`、`MemoryDistiller` 全部共享**同一个** `secretStore` 与**同一个** `aiConfigRepository`。

### 2. `AndroidKeystoreSecretStore` 密文格式、IO 边界与密钥轮换协议
- 抽出纯 Kotlin `SecretCipher` 接口（JVM 单测用软件 AES-256-GCM 覆盖）与 Android 实现 `AndroidKeystoreCipher`（`AndroidKeyStore` AES-256-GCM，`KeyGenParameterSpec`，`minSdk = 26` 原生支持，0 第三方依赖）。
- **强制 IO 线程边界**：`AndroidKeystoreSecretStore` 注入 `ioDispatcher: CoroutineDispatcher = Dispatchers.IO`，**全部文件读写与 Cipher 加解密必须在 `withContext(ioDispatcher)` 内执行**，`Mutex` 仅负责协程互斥，绝不依赖 UI 调用方手动切线程。
- **版本化密文信封**（路径 `filesDir/secrets/keystore_secrets.enc`，原子写 `.tmp.<uuid> -> fsync -> atomic rename`）：
  - 魔数 `STMS`（4 bytes）+ `schemaVersion = 1`（2 bytes）+ `keyAliasVersion`（2 bytes）+ `ivLength = 12`（1 byte）+ **每次重写强制全新随机 12-byte GCM IV** + `AAD = magic || schemaVersion || keyAliasVersion` + `ciphertext || 16-byte GCM tag`。
  - **硬上限**：密文总大小 ≤ `1 MiB`，条目数 ≤ `256`，key ref ≤ `128 chars`，单条 secret ≤ `8 KiB`。
- **可恢复密钥轮换协议（与 AI 配置事务强互斥，绝不破坏备份恢复）**：
  1. 密钥轮换与 `PersistentAiConfigRepository` 的全部写事务/备份操作共用**同一把协调写锁（`secretTransactionMutex`）**，轮换前必须确认磁盘上不存在任何未清理的 `tx_backup_<txId>.enc`（若有则拒绝/等待 pending 事务完成）；
  2. 所有 `tx_backup_<txId>.enc` 密文均采用相同的版本化信封格式并携带 `keyAliasVersion`；
  3. 轮换步骤：创建新 alias `stmini_secret_v{N+1}` → 用旧 alias `v{N}` 解密主密文 → 用新 alias `v{N+1}` 与新随机 12-byte IV 重加密写入 `.tmp.<uuid>` 并 `fsync` → **先验证用新 alias 对 `.tmp` 往返解密成功** → 原子 `rename` 替换主文件；
  4. **仅在主文件替换成功且确认不存在任何引用旧 `keyAliasVersion` 的 `tx_backup_*.enc` 后**，才删除旧 alias（若启动恢复时仍有旧 alias 与已完成的旧备份残留，先完成所有 pending AI 事务恢复与备份清理，再幂等清理旧 alias；若旧 alias 删除失败仅记录非致命日志，下次启动可重复清理；若在 rename 前崩溃，旧文件与旧 alias 完好无损）。
- **Fail-Closed 红线**：文件损坏、魔数/版本非法、GCM tag 失败或 `KeyPermanentlyInvalidatedException` 时，**绝不静默生成新密钥覆盖原文件**，保留原文件并上报 `DomainError.IntegrityFailed("secret_store_corrupted", ...)`，日志/异常零明文。

### 3. `PersistentAiConfigRepository` 跨存储崩溃恢复与精确 Schema 矩阵
- **强制 IO 线程边界**：所有 `RecoverableBlobStore` 与 `SecretStore` 持久化操作均在注入的 `withContext(ioDispatcher)` 内执行，`Mutex` 仅做互斥；单测验证从 Main/受限 dispatcher 调用不会在调用线程执行阻塞文件 I/O。
- **应用层可崩溃恢复的旧密钥备份协议**：
  - `AndroidKeystoreSecretStore`（以及测试用内存/文件实现）额外实现应用层接口 `TransactionalSecretBackupStore`（不改 `:core-model` 的 `SecretStore`），提供加密备份读写：`writeEncryptedBackup(txId, refsToBackup)` / `restoreEncryptedBackup(txId)` / `deleteEncryptedBackup(txId)`（使用同一 `SecretCipher` 写入独立原子文件 `filesDir/secrets/tx_backup_<txId>.enc`）。
  - 凡涉及写/覆盖/删除任何密钥的操作（含 Provider 主密钥、PoolEntry override 密钥、敏感 Header 密钥、`forceDetach` 关联删除的全部密钥），严格执行 4 步事务：
    1. 用 `writeEncryptedBackup(txId, affectedRefs)` 原子落盘**全部受影响旧密钥的加密备份**（记录每个 ref 原本是否存在及旧密文值）；
    2. 在 `RecoverableBlobStore` 写入 `ai_config_tx_journal`（状态 `PENDING`，含 `txId`、`oldConfigSnapshot`、`newConfigSnapshot`、`affectedSecretRefs`、`newlyAddedSecretRefs`、`deleteSecretRefs`、`createdAtEpochMs`）；
    3. 执行 `SecretStore` 写入（更新/新增）→ 原子落盘 `ai_config_snapshot`（版本化 JSON）→ 执行 `deleteSecretRefs` 删除；
    4. 标记日志 `COMMITTED` 并删除 `tx_backup_<txId>.enc` 与已完成日志。
  - **启动崩溃恢复与孤儿备份清理（`recoverOnStartup()`）**：
    1. 若存在未完成的 `PENDING` 日志：
       - **情况 A（`ai_config_snapshot` 尚未推进到 `newConfigSnapshot`）**：调用 `restoreEncryptedBackup(txId)`（按备份信封内的 `keyAliasVersion` 解密）还原所有被覆盖或误删的旧密钥（含同名 `secretRef` 被覆盖或 `Clear` 的情况），删除 `newlyAddedSecretRefs` 中原本不存在的孤立新密钥，回滚配置为 `oldConfigSnapshot`，标记日志 `ORPHANED` 并清理备份文件；
       - **情况 B（`ai_config_snapshot` 已推进到 `newConfigSnapshot`）**：重放剩余 `deleteSecretRefs` 删除动作，标记日志 `COMMITTED` 并清理备份文件；
       - 任一步解密或恢复失败 → **fail-closed 返回 `DomainError.IntegrityFailed`**，绝不降级为空密钥或发布不完整配置。
    2. 扫描磁盘上全部 `tx_backup_<txId>.enc` 清理孤儿备份（覆盖“写完备份但未写日志即崩溃”的窗口）：
       - 对应 `PENDING` 日志 → 已在第 1 步参与恢复；
       - 对应 `COMMITTED` / `ORPHANED` 日志 → 安全删除；
       - 无任何日志引用 → 记录脱敏完整性审计事件后安全删除（删除失败则保留并于下次启动重试）；
    3. 待全部 pending 事务与孤儿备份清理完毕后，方可触发旧 Keystore alias 的幂等清理。
- **1:1 真实字段版本化 JSON Schema（`schemaVersion = 1`）**：
  - **`AiProviderConfig`（全 11 字段）**：`id`, `name`, `kind`, `baseUrl`, `apiWireMode`（非 `OPENAI_COMPATIBLE` 必为 `null`）, `defaultHeaders`（仅明文存储非敏感 Header）, `additionalSensitiveHeaderNames`, `secretRef`, `hasApiKey`, `enabled`, `updatedAtEpochMs`。
  - **`AiPoolEntry`（全 10 字段）**：`id`, `providerId`, `modelId`, `displayName`, `priority`, `weight`, `enabled`, `overrideSecretRef`, `hasOverrideApiKey`, `sampling`。
  - **`SamplingConfig`（全 7 字段）**：`temperature`, `topP`, `topK`, `maxOutputTokens`, `presencePenalty`, `frequencyPenalty`, `stopSequences` —— `OptionalField<List<String>>` 显式编码为 `{"state":"unset"}` vs `{"state":"explicit","values":[...]}`，严格区分 `Unset` 与空列表 `[]`。
  - **`AiRoutingConfig`（精确 1:1 对齐 `LlmModels.kt:10` 全部 5 字段 + 同 `JvmRepositories.kt:219-225` 范围校验）**：
    - `stickySessionEnabled: Boolean`
    - `cooldownSeconds: Int`（校验 `>= 0`）
    - `maxFailoverAttempts: Int`（校验 `>= 0`）
    - `connectTimeoutMs: Long`（校验 `> 0`）
    - `readTimeoutMs: Long`（校验 `> 0`）
- **敏感 Header 确定性 Fail-Closed 策略**：
  - 保存时按内置敏感 Header（大小写不敏感：`Authorization`, `X-API-Key`, `Api-Key`, `X-Goog-Api-Key`, `Cookie`, `Proxy-Authorization` 等）+ `additionalSensitiveHeaderNames` 剥离敏感 Header，加密存入 `SecretStore`（ref 为 `header:${provider.id.value}:${normalizedName}`），配置文件仅记录 `encryptedHeaderNames`；
  - 启动加载时从 `SecretStore` 还原全部已记录的敏感 Header：**若任一敏感 Header 缺失或解密失败，直接 fail-closed 返回 `DomainError.IntegrityFailed("missing_sensitive_header", ...)`，绝不发布到 `StateFlow`、绝不以空 Header 静默放行，应用启动进入 `Failed` 状态**；
  - 启动时依据 `secretStore.has(...)` 重算 `hasApiKey` / `hasOverrideApiKey`；校验所有 `AiPoolEntry.providerId` 引用完整性；`SecretUpdate.Keep` 时禁止变更 `secretRef`（返回 `DomainError.Validation("immutable_secret_ref", ...)`）。

### 4. `AndroidSafByteIo` 有界缓冲适配与异常转换边界
- **契约定位**：Phase 3A 冻结 `:core-model` 的 `ByteSource.readAll(): ByteArray` 与 `ByteSink.write(bytes: ByteArray)`，`AndroidSafByteIo` 定位为**有界缓冲适配器（Bounded Buffered Adapter）**，全程运行在 `Dispatchers.IO`。
- **读取（`SafByteSource`）**：读取前检查 `AssetFileDescriptor.length`（超限 `32 MiB` 立即中止）；未知长度时 `64 KiB` 分块读取并用 `Long` 计数限流；`openInputStream(uri) == null` 或超限时抛出不含敏感信息的 `SafIoException(code, message)`；文件名取自 `OpenableColumns.DISPLAY_NAME`，归一化扩展名大小写、剥离 `/` `\` `..`、空名回退 `"imported_asset.bin"`，实际格式由 Codec 决定。
- **写入（`SafByteSink`）**：上限 `32 MiB`，先写入 `filesDir/tmp_export/<uuid>.tmp` 校验完整字节数后再复制到 SAF `Uri` 并删临时文件；异常抛出 `SafIoException`，并在 UI 明确提示“SAF 目标可能不完整，请重试”。
- **App 层统一异常边界与错误码优先级（`SafAssetTransferCoordinator`）**：所有调用 `characterFacade.importCard(source, name)` / `exportCard(id, format, sink)` 及 JSON 导入/导出的入口统一由 `SafAssetTransferCoordinator` 包装，按固定优先级转换为 `DomainResult.Err`（**绝不让异常穿透 ViewModel 协程**）：
  1. 大小超限 → `DomainError.Validation("file_too_large", ...)`；
  2. Uri 无法打开 → `DomainError.Validation("saf_open_failed", ...)`；
  3. Provider 读写 I/O 失败 → `DomainError.Validation("saf_io_failed", ...)`；
  4. Codec 解析/校验错误 → 原样保留底层 `DomainError`；
  5. `SecurityException`（SAF 权限失效）映射为 `DomainError.AuthOrConfig("saf_permission_denied", ...)`，绝不把 `SecurityException` 或 `OutOfMemoryError` 直接裸露为普通用户文案（`Error` 级如 `OutOfMemoryError` 不伪装成普通业务校验错误）。

---

## 二、Batch 3A.2 · 极简 4-Tab 调试壳子与「新手 1 秒上手 / 高玩精细可控」设置架构

### 1. 设置与界面信息架构铁律（贯穿 Phase 3A & 3B）
为了既让**第一次打开 App 的普通用户 1 秒看懂、打开即用**，又让**高玩拥有 100% 精细调校能力且不干扰普通玩家**，全站（尤其 `Settings` 与 `Resources`）严格分层：
- **L1 · 新手 1 秒上手层（默认可见，零术语噪音）**：
  - `Settings` 首屏只呈现 3 张最直觉的卡片：**① AI 连接（服务商类型 + Base URL + API Key + 模型名 + 一键「测试连接」）**、**② 外观（深/浅色）**、**③ 展开「高玩高级设置」入口**；
  - `Characters` 首屏直接是大按钮「导入角色卡」+ 角色列表，点一下直接开聊；
  - `Chat` 首屏就是干净的对话流 + 输入框，消息长按/折叠按钮才展开调试操作（Swipe/重生成/分支/沙箱渲染）。
- **L2 · 高玩精细调校层（默认折叠或二级面板，按需展开）**：
  - **AI 网关高级设置**：多 Key 模型池（优先级/权重/override Key）、`SamplingConfig` 全 7 项精确参数（`temperature`/`topP`/`topK`/`maxOutputTokens`/`presencePenalty`/`frequencyPenalty`/`stopSequences`）、`AiRoutingConfig` 5 项精细参数（`stickySessionEnabled`/`cooldownSeconds`/`maxFailoverAttempts`/`connectTimeoutMs`/`readTimeoutMs`）、自定义 `defaultHeaders` & `additionalSensitiveHeaderNames`、`resolvePlanSummary` 路由预览、4 步诊断明细、脱敏请求日志；
  - **资源与生态高级区（`Resources`）**：世界书/预设/正则/人设、BASS 长期记忆（Atoms/Profile/Checkpoint/召回预览/手动压缩与蒸馏）、扩展与沙箱诊断（`BridgeSecurityPolicy`、Epoch 状态与重建）、STscript 调试台。

### 2. WebView 宿主所有权、诊断快照与完整 Epoch 重建状态机
- **稳定节点持有 + 独立有限高度容器**：
  - `StminiWebViewHost` 仅由 `ChatScreen` 的稳定根节点持有，通过 `remember(context, container, hostGeneration)` 创建；**`ChatViewModel` 严禁持有 `StminiWebViewHost` 或 `WebView`**；
  - `ChatScreen` 使用 `Column`：上方工具条 + 中部 `LazyColumn(Modifier.weight(1f))` + 下方独立可折叠有限高度（`240.dp`~`360.dp`）沙箱面板承载唯一 `AndroidView(factory = { host.view })`，严禁在 `LazyColumn` Item 中创建 `AndroidView`。
- **容器级 `WebViewHostCoordinator` 所有权、串行化与完整异步重建协议**：
  - 定义 `data class WebViewHostStatus(val generation: Long, val runtimeId: String?, val scopeEpoch: Long?, val state: HostLifecycleState)`（`UNINITIALIZED` / `CREATING` / `READY` / `CLOSING` / `CLOSED` / `RENDERER_GONE`），由容器级 `WebViewHostCoordinator` 持有 `StateFlow<WebViewHostStatus>` 与 `StateFlow<Long>`（`hostGeneration`），**Coordinator 本身不延长 `WebView` 生命周期，仅通过显式 `attach(generation, host)` / `detach(generation, host)` 跟踪当前存活宿主**；
  - `StminiWebViewHost` 新增可等待的挂起清理方法 `suspend fun clearCardsAndCloseAndRevoke()`（先在内部 `lifecycle` 串行执行完全部卡片 `retire` 并等待完成，再执行 `close()` 与 `revokeEpoch` 直至状态进入 `CLOSED`），彻底消除 `removeCard()` 异步 fire-and-forget 与 `revokeEpoch` 之间的竞态；
  - `requestRebuild(reason)` 使用 `Mutex` 串行化并支持**重建合并（coalescing）**：
    1. 若连续收到多次 `requestRebuild()`（或 `onRenderProcessGone` 与手动撤销同时触发），合并为单次重建，不会产生重复重建风暴；
    2. 若当前已挂载 `host`：先等待 `host.clearCardsAndCloseAndRevoke()` 完全到达 `CLOSED` 状态，**确保旧 WebView 完全关闭后**才递增 `hostGeneration`，绝不同时存活两个 WebView；
    3. 若触发重建时 `ChatScreen` 当前未组合（`attachedHost == null`）：标记 `pendingRebuild = true` 并直接撤销旧 epoch（若存在）+ 递增 `hostGeneration`，待用户切回 `ChatScreen` 重新组合时自然以新 `hostGeneration` 创建全新 Host；
    4. 新 Host 创建并 `attach(generation, newHost)` 后执行 `loadHostPage()`；**所有旧 Host 的异步回调（`onPageFinished` / `onRenderProcessGone` / `status` 更新）必须核对 `generation == currentGeneration`**，旧回调一律忽略，绝不污染新 Host；
    5. 在 Host 达到 `READY` 之前收到的卡片渲染请求缓存在 Coordinator 的 `pendingRenderRequest`（仅保留最新一条），待新 Host 进入 `READY` 后自动派发唯一一次 `putCard(...)`；
    6. 切换 `ChatId`、在 `Resources -> Extensions` 点击「撤销当前 Epoch」、以及 `onRenderProcessGone` 全部统一走 `WebViewHostCoordinator.requestRebuild(...)`。
- **精确命名参数调用 `putCard`**：
  - 仅在 `LaunchedEffect(renderRequest, hostGeneration)`（主线程）中执行，前置校验 `floorId` 合法（`[A-Za-z0-9_-]{1,64}` 且 `!= "host"`）、`html.length <= 512 * 1024`、`summary.length <= 4096`，使用命名参数：
    ```kotlin
    host.putCard(
        floorId = request.floorId,
        html = request.html,
        summary = request.summary.take(4096),
        capabilities = request.requestedCapabilities,
        chatId = request.chatId,
        messageId = request.messageId,
        swipeIndex = request.swipeIndex,
        extensionId = request.extensionId,
    )
    ```
  - HTML 来源：经 `HtmlRenderDecisionEngine` 判定当前消息正文（`message.text`）或用户显式触发当前消息/角色卡 `first_mes` 渲染。

### 3. 全部 4 个 Tab 与真实 Facade 签名 1:1 对齐
- **Tab 1 · `Chat`**：
  - 严格携带当前 `activeSession.summary.revision` 调用 `editMessage(chatId, messageId, baseRevision, newText)`；严格传递 `swipeMessage(chatId, messageId, swipeIndex)`、`forkBranch(chatId, fromMessageId)`、`previewPrompt(chatId, draftInput)`、`distillMemories(chatId)`、`cancelGeneration(activeChatId)`；遇 `Conflict` 自动刷新 `openSession(chatId)`。
  - **流式草稿状态**：`ChatViewModel` 维护与当前 `chatId` 绑定的 `streamingDraftText` / `streamingDraftThinking`（忽略非当前 `chatId` 的旧流事件），收到 `Completed` 后从 `activeSession` 刷新历史并清草稿；`Failed`/`Cancelled` 清草稿且不污染历史消息。
  - **审批弹窗（进程内语义明确标注）**：订阅 `extensionFacade.pendingApprovals`，按钮标注「拒绝 / 仅本次允许（`persist=false`）/ 本会话持续允许（`persist=true`，重启后重置）」，传入 `request.revision` 调用 `resolveApproval(requestId, allow, persist, expectedRevision)`。
- **Tab 2 · `Characters`**：
  - SAF 导入管线：`SafAssetTransferCoordinator.importCard` → `CapabilityManifestDetector().detect(result.character.rawDocument)` → 读取 `summary.containerFormat` / `specVersion` → 弹窗展示规格、L0–L3、能力清单、unsupported capabilities 与 `result.warnings`。
  - 新建群聊弹窗明确采集：`name: String`、多选 `memberIds: List<CharacterId>`（≥ 1）、`strategy: GroupActivationStrategy`（默认 `NATURAL`）→ 调用 `groupFacade.createGroup(name, memberIds, strategy)` → 成功后调用 `chatFacade.createGroupSession(group.summary.id)` 并跳转 `Chat`。
- **Tab 3 · `Resources`**（4 个调试子页）：
  1. **资源管理**：SAF JSON 导入/导出严格限定在 `ResourceFacade` 真实支持的 **Worldbook / Preset / QuickReply** 三类；**Regex / Persona** 仅提供列表、新建、补丁编辑、删除；开关全局世界书必传 `activeWorldbookState.value.revision` 作为 `baseRevision`。
  2. **BASS 记忆中心**：`summary`、`listRecallAtoms`、`getRecallProfile`、`getMemoryCheckpoint`、`previewRecall`、`triggerCompaction`、`distillMemories`。
  3. **扩展与沙箱诊断**：展示 `runtimeState`、`pendingApprovals`、`WebViewHostStatus`（含 `runtimeId`/`scopeEpoch`/`state`）、一键「撤销 Epoch 并重建沙箱」（走 `requestRebuild()`）；外链开关标注「当前进程调试开关」，通过显式辅助函数调用 `BridgeSecurityPolicy.of(...)` 保留全部 6 个既有字段后调用 `extensionFacade.updateBridgeSecurityPolicy(updated)`：
     ```kotlin
     fun BridgeSecurityPolicy.withAllowExternalHttps(enabled: Boolean): BridgeSecurityPolicy =
         BridgeSecurityPolicy.of(
             maxMessageBytes = maxMessageBytes,
             maxJsonDepth = maxJsonDepth,
             maxIdentifierLength = maxIdentifierLength,
             maxStringValueLength = maxStringValueLength,
             requestTimeoutMs = requestTimeoutMs,
             allowExternalHttps = enabled,
             allowedExternalHttpsHosts = allowedExternalHttpsHosts,
         )
     ```
  4. **STscript 调试台**：直接执行脚本并展示输出/错误。
- **Tab 4 · `Settings`**：按「L1 新手 1 秒配置 AI → 一键测通；L2 折叠展开高玩高级设置（池/采样/路由 5 字段/敏感 Header/计划预览/4 步诊断/脱敏日志）」组织。

---

## 三、分层测试与 Phase 3A 出口标准
- **JVM 单元测试（`:app:test`）**：`SecretCipher` 密文格式/唯一 IV/密钥轮换/损坏 fail-closed、`PersistentAiConfigRepository` 全字段与 `OptionalField` 往返/敏感 Header 缺失 fail-closed/同名覆盖与删除的崩溃恢复、非阻塞 Main dispatcher 调用验证、`SafAssetTransferCoordinator` 异常转 `DomainResult`、4 个 ViewModel 核心状态流（含流式草稿隔离、`baseRevision` 冲突刷新、`hostGeneration` 重建触发）。
- **Android 真机测试（`:app:connectedDebugAndroidTest`）**：真实 `AndroidKeyStore` AES-256-GCM 加密/解密/重启重载、真实 `ContentResolver`/SAF 读写与上限拦截、既有 `WebViewChromiumTest` 保持全绿。
- **真机手工烟测**：新手 1 秒配好 AI → 强杀重启配置与 Key 仍在 → 4 步诊断全绿 → SAF 导入真实 PNG/CharX 卡片（看 V1–V3 与 L0–L3）→ 流式对话与 `<think>` → 沙箱渲染卡片 + 审批弹窗 → **切到 `Characters` Tab 再切回 `Chat` Tab** 验证 Host 自动重建、卡片重挂且旧 frame 不再能访问当前会话 → 切换会话或手动撤销 Epoch 后沙箱自动重建仍可正常渲染 → BASS 记忆召回/蒸馏 → SAF 无损导出。
