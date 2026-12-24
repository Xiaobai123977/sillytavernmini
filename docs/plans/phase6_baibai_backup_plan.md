# Phase 6 实施方案：柏宝绘（P6A）+ 极简流式整库无损备份恢复（P6B）（v1.1 · 已单次核验定稿）

- **基线**：`D:\STmini\stmini_android` `origin/main @ f63e5f8`（P1–P5 全部完成、全 6 模块 59 套测试全绿）
- **对照参考源码**：
  - 柏宝绘：`D:\STmini\fixtures\real-repos\ST-BaiBai-Image`（核心参照：`src/generate.ts`、`src/backends/nai.ts`、`src/backends/comfyui.ts`、`src/backends/comfyTemplates.ts`、`src/autoTag/protocol.ts`、`src/autoTag/charAnchors.ts`、`src/state/charTags.ts`）
  - 整库备份：`D:\codex\BASS\lib\data\backup\backup_archive.dart`、`backup.dart`
- **铁律**：
  1. **第一性原则 + 最简单最干净**：防爆/防 OOM/防死循环/防写半截/防跨聊串话/守住 6 模块依赖拓扑（`:core-storage`、`:core-llm`、`:core-engine`、`:core-runtime` 仅依赖 `:core-model`；`:core-model` 与 `:core-runtime` 0 Android、0 `File`/`Path`）；
  2. **防御是为了稳定，不是为了防御**：不抄原版 200KB Vue 历史版本迁移代码、不抄 GitHub 自动更新、不做多余加密/权限/审批/CAS 乐观锁，**不加原版源码/插件里没有的无意义防御**；
  3. **轻快高价值测试**：纯 JVM 核心用 JUnit 5 秒级契约 + 反例测试（MockWebServer / 真实临时目录），不写脆弱 UI 模拟测试。

---

## 一、P6A：柏宝绘（`ST-BaiBai-Image`）精简原生后端

### 1. `:core-model` — `ImageGenModels.kt` + `ImageGenFacade` / `ImageGenPort`
- **渠道配置 (`ImageGenConfig`)**：
  - `backend: ImageBackendKind`（`NAI`、`COMFYUI`；按单次核验砍掉原版没有的 OpenAI Images 额外渠道）、`autoPlanOnReply: Boolean`、`autoGenerateImages: Boolean`、`convertToJpg: Boolean`、`maxImagesPerTurn: Int = 2`、`displaySize: String = "medium"`、`immersiveDisplay: Boolean = false`、`plannerChannelProviderId: ProviderId? = null`、`plannerModelId: String? = null`、`customPlannerPrompt: String? = null`、`excludedCharacterIds: Set<String>`、`excludedWorldbookIds: Set<String>`。
  - **NovelAI**：
    - 多接入点 `NaiEndpoint(id, name, baseUrl, secretRef, maxConcurrency = 1)`（内置默认官方接入点 `https://image.novelai.net`）；
    - 多套出图方案 `NaiPlan(id, name, endpointId, model, sampler, noiseSchedule, steps, scale, cfgRescale, portraitSize, landscapeSize, orientationLock, enableNaturalLanguage, artistPresetId, qualityTagsOverride, negativeOverride, activeVibes: List<NaiVibeRef>, activePreciseRefs: List<NaiPreciseRefConfig>)`；
    - 画师串库 `ArtistPreset(id, name, positiveTags, qualityTags, negativeTags, previewMediaId)`；
    - Vibe 条目 `NaiVibeItem(id, name, mediaId, encodedByModel: Map<String, String>)`（支持导入/导出 `.naiv4vibe` JSON）；
    - **精准参考图（Precise Reference，对齐 `nai.ts`）**：`NaiPreciseRefItem(id, name, mediaId, type: CHARACTER | STYLE | CHARACTER_AND_STYLE, strength, fidelity)`，按源码处理 NAI 4.5/5 支持判定与 V5 Medium 不支持差异。
  - **ComfyUI**：
    - 接入点 `ComfyServer(id, name, baseUrl, maxConcurrency = 1)`；
    - 工作流方案 `ComfyPreset(id, name, serverId, kind: ILLUSTRATION | COMIC, mode: SIMPLE | CUSTOM, simpleConfig: ComfySimpleConfig, workflowJson: String, portraitSize, landscapeSize, orientationLock, enableNaturalLanguage)`；
    - **漫画分镜支持（对齐 `mossLayout.ts` & `protocol.ts`）**：支持 `ComicLayout` / `buildMossPrompt` 生成分镜正向提示词。
- **角色固定外貌库 (`CharAppearanceEntry`)**：
  - 8 个标准字段（对齐 `charTags.ts`）：`fandom`, `sex`, `hair`, `eyes`, `skin`, `body`, `extra`, `outfit` + `raw` + `nl` + `source (MANUAL/AI)` + `history: List<CharAppearanceChange>`（支持回滚，上限 50 条）；
  - 分**全局冻结库**（`scope = "global"`，AI 永不修改，渲染带 `[locked]`）与**聊天级档案**（`scope = "chat:<id>"`，同名条目覆盖全局，支持一键提升至全局 / 复制覆盖 / 按历史回滚）。
- **楼层配图记录 (`FloorImageRecord`)**：
  - `id`, `chatId`, `messageId`, `swipeIndex`, `prompt`, `nl`, `negative`, `characters: List<ImageCharacterPrompt>`, `orientation: PORTRAIT | LANDSCAPE`, `seed: Long`, `status: QUEUED | GENERATING | READY | FAILED | CANCELLED`, `mediaId: MediaAttachmentId?`, `errorMessage: String?`, `meta: ImageGenMeta`（记录模型、画师串、vibe、采样参数供回溯）, `createdAtEpochMs`。
- **端口与门面**：
  - `ImageGenClient`（`:core-model` 端口，`:core-llm` 实现）；
  - `ImageGenRepository`（`:core-model` 端口，`:core-storage` 实现）；
  - `ImageGenFacade`（`:core-model` 接口，`:core-engine` 实现，暴露 `config: StateFlow<ImageGenConfig>`、`globalAppearances: StateFlow<List<CharAppearanceEntry>>`、`floorImages: StateFlow<Map<ChatId, List<FloorImageRecord>>>` 以及规划/生成/重绘/改词/AI重写单张/取消/删图/外貌库 CRUD/画师串 CRUD/vibe 导入导出/ComfyUI 拉模型方法）。

### 2. `:core-llm` — `OkHttpImageGenClient.kt`
- **NovelAI (`POST {base}/ai/generate-image`)**：
  - 自动规范补齐 `/ai/generate-image` 与 `/ai/encode-vibe`；支持官方站与任意第三方兼容站；
  - 正确处理 `nai-diffusion-4-5-*` / `nai-diffusion-5-*` 的 `v4_prompt`（含 `caption.base_caption` + `caption.char_captions` 多角色提示词）与 `v4_negative_prompt`、`naiDefaultQualityTags` / `naiDefaultUndesired`、以及 `nai-diffusion-5-full-medium` 官方固定参数（`steps = 14`, `sampler = "k_euler_ancestral"`）；
  - 携带 vibe 编码（`reference_image_multiple` / `reference_strength_multiple`）与 `.naiv4vibe` 编码接口 `/ai/encode-vibe`，以及精准参考图参数（对照 `src/backends/nai.ts` `director_reference_*` 精确字段与 V5 Medium 能力差异）；
  - 从 ZIP 响应流解出第一张图片字节（单图上限 `32 MiB` 防 OOM）；
  - **仅对 429 / 暂时性网络故障退避重试（最多 3 次，尊重 `Retry-After`，绝不重试 400/401/402/403 等确定性错误）** + **每接入点独立 `Semaphore(maxConcurrency)`**；支持协程取消立即中止。
- **ComfyUI**：
  - `renderWorkflowTemplate`：解析 JSON 后递归替换 `%prompt%`、`%negative_prompt%`、`%seed%`、`%nl%`、`%width%`、`%height%`（其中整串等于 `%seed%` / `%width%` / `%height%` 替换为 JSON 数值，不破坏节点类型）；漫画方案用 `buildMossPrompt` 生成分镜提示词；
  - **简易模式**：内置 Checkpoint 与 Flux 基础 API 工作流模板，支持 `GET /object_info` 拉取可用 Checkpoint/VAE/CLIP/LoRA 列表；
  - 提交 `POST /prompt` → 轮询 `GET /history/{prompt_id}`（500ms 间隔，支持取消，超时 10 分钟防挂死）→ **`GET /view?filename=...&subfolder=...&type=...`**（严格按输出文件构造查询参数）拉取图片字节（32 MiB 防 OOM）；
  - 同样接入每服务器独立 `Semaphore(maxConcurrency)`。

### 3. `:core-engine` — `ImagePromptPlanner.kt` + `ImageGenFacadeImpl.kt`
- **剧情分析与规划 (`ImagePromptPlanner`)**：
  - 构建包含最近剧情 + 角色固定外貌库文本（`buildLibraryText`，全局锁定条目带 `[locked]`）+ `{{#nl}}...{{/nl}}` / `{{^nl}}...{{/nl}}` 条件模板的规划提示词；
  - 宽松解析 LLM 返回的 JSON（自动剥离 `<think>` 与 markdown 代码块，单条坏数据跳过不连坐整批）：提取 `images`（`tag`/`nl`/`negative`/`characters`/`size`）与 `changes`（`new` 建档或字段变更）；
  - 先把合法 `changes` 落入聊天外貌库（绝不改全局锁定条目），再对 `tag`/`nl` 做兜底 `@角色名` 替换（防 AI 偶发输出占位符）。
- **队列、控制与生命周期 (`ImageGenFacadeImpl`)**：
  - 监听或由 `ChatFacadeImpl` 回复完成后异步触发（绝不阻塞聊天主流程）；
  - 支持单楼手动规划、单张同词重绘、修改提示词再出图、AI 重写单张提示词（只动该张、不动同楼其他图）、取消在途任务（通过 `Job` map 精准取消）；
  - 生成图可选经现有图片编码器转 JPG 省空间，写入 `MediaAttachmentStore` 并更新 `FloorImageRecord`；
  - **删聊天联动**：删除聊天时清理该聊天的 `FloorImageRecord`、聊天外貌库与关联图片附件。

### 4. `:core-storage` — `JvmImageGenRepository.kt`
- 直接基于 Step 1 瘦身后的 `RecoverableBlobStore` 原子读写 `imagegen-config`、`imagegen-global-appearances`、`imagegen-chat-appearances:<chatId>`、`imagegen-floor-images:<chatId>`，单 `Mutex` 串行写，零额外状态机。

---

## 二、P6B：极简流式高效压缩整库无损备份 / 恢复

### 1. `:core-model` — `BackupModels.kt` + `BackupFacade`
- `BackupExportOptions(includeSecrets: Boolean = false)`
- `BackupRestoreMode { OVERWRITE, MERGE }`
- `BackupReport(counts: Map<String, Int>, skippedCounts: Map<String, Int>, blobsCount: Int, includedSecrets: Boolean, warnings: List<String>)`
- `BackupFacade`：暴露流式导出/恢复接口（通过 `:core-model` 抽象流/字节端口，0 `File`/`Path` 依赖）。

### 2. `:core-storage` — `RecoverableBlobStore` 流式补齐 + `ZipBackupService.kt`
- **为 `RecoverableBlobStore` 补齐流式辅助**：
  - `openInputStream(key: String): InputStream?`（直接打开对应不可变 `.blob` 文件的 `FileInputStream`，零整文件进内存）；
  - `blobSize(key: String): Long?`。
- **混合压缩流式归档（`.stmini.zip`，约 350–450 行）**：
  - **文本段（`ZipEntry.DEFLATED`, level 6）**：
    - `manifest.json`（`kind = "stmini.backup"`, `version = 1`, `exportedAtEpochMs`, 每项 `sha256` + `size`）
    - `assets/{characters,worldbooks,presets,regex,quick_replies,personas,groups}.json`
    - `chats/id_<base64Url(id)>.jsonl`（一聊一文件，无损编码零碰撞）
    - `memory/memory_state.json`（原子/档案/Checkpoint，不塞衍生向量索引）
    - `runtime/runtime_state.json`（全部持久化扩展变量、脚本树、小白X文档、扩展设置）
    - `imagegen/imagegen_state.json`（柏宝绘全部配置、画师串、vibe、外貌库、楼层配图索引）
    - `config/{app_settings,ai_config,speech_config}.json` + 可选 `config/secrets.json`（仅 `includeSecrets = true` 时通过 `PlainFileSecretStore.exportAll()` 写入）
  - **二进制段（`ZipEntry.STORED` 不重复压缩 + `sha256` 去重）**：
    - `blobs/<sha256前16位>_<safeName>`：覆盖角色卡原容器（PNG/CharX/BYAF）、聊天媒体附件、柏宝绘生成图与画师预览图；
    - 写入 `STORED` 条目前，对磁盘源文件用 **64 KiB 固定缓冲**流式扫一遍算出 `size`、`crc32`、`sha256`，再流式拷入 `ZipOutputStream`（大备份不整包驻留内存）。
- **两阶段原子无损恢复（不先清旧留半套库）**：
  - **阶段 1（流式验包）**：纯流式处理 + 仅保留防 ZIP Slip（禁 `..`/绝对路径）与合理条目上限（`10,000`），**不设拍脑袋的 512 MiB 硬拒阈值**（具体大备份容量留 P8 真机实测）；核对 `manifest.json`、各段合法性与所有引用 `blobs/` 条目齐全且 `sha256` 匹配；不通过直接中止、**不动任何现有数据**；
  - **阶段 2（单批原子切换 + 失败保旧库）**：
    - 所有 `RecoverableBlobStore` 托管的数据（资产/聊天/记忆/扩展/柏宝绘/媒体）先准备好全部 `put`/`delete` 操作集，**通过单次 `blobStore.commitBatch(ops)` 一次性原子替换 `index`**（覆写模式不提前清旧库，写入任一失败时旧 `index` 完好无损）；
    - 独立 JSON 配置文件（`ai_config.json` / `speech_config.json` / `secrets.json`）通过 `AtomicJsonFile` 写入并在异常时回退旧快照；
    - 切换完成后统一刷新全部仓库与配置 `StateFlow`，返回结构化 `BackupReport`。

### 3. `:app` 接线
- `StminiAppContainer` 注入 `ImageGenClient`、`ImageGenRepository`、`ImageGenFacade`、`ZipBackupService` / `BackupFacade`；
- 对接 `ContentResolver.openOutputStream(uri)` / `openInputStream(uri)`，零临时中转文件（UI 完整表单留待 P7 按发起人 UI 范式一起做）。

---

## 三、纯 JVM 验收测试矩阵（轻快秒级）
1. **P6A**：
   - `ImagePromptPlannerTest`：`<think>`/代码块宽松解析、全局 `[locked]` 不被修改、合法变更落库、回滚历史、兜底 `@角色名` 替换、`{{#nl}}`/`{{^nl}}` 条件模板；
   - `OkHttpImageGenClientTest`（MockWebServer）：NAI v4.5/v5 多角色 `v4_prompt` + `5-full-medium` 固定参数 + ZIP 解图 + 429 `Retry-After` 退避 + 每端点并发限制；ComfyUI 占位符数值替换（`%seed%`/`%width%`/`%height%`）+ `/prompt`→`/history`→`/view` 轮询与取消；OpenAI Images 空 Key + `b64_json`/`url`；32 MiB 防 OOM 反例；
   - `ImageGenFacadeTest`：自动/手动触发、重绘/改词/AI重写单张、取消任务、删聊天联动清理外貌库与图片。
2. **P6B**：
   - `ZipBackupServiceTest`：全库（含角色原容器、聊天、附件、记忆、变量、配置、Key、柏宝绘数据与图片）流式导出 → 清空 → 覆盖恢复 100% 字节与语义一致；合并恢复保留已有 ID；同图 `sha256` 去重仅存 1 份；不导 Key 时缺 `secrets.json` 且报告明示；反例（缺 manifest、损坏 ZIP、ZIP Slip、超 512 MiB 防爆、缺失引用 blob）全部中止且不破坏旧库。
