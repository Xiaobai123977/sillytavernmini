# STmini Android · Phase 4（前置外围能力）设计方案：1:1 移植 BASS 四大成熟子系统 + `models.dev` 现代化模型目录（v2.7）

- **版本**：v2.7（明确 `CHAT_COMPLETIONS` 与 `RESPONSES` 的官方 PDF 契约依据、默认门控、手动 `pdfOverride` 覆盖规则与独立准入测试矩阵）
- **基线**：`D:\STmini\stmini_android` `main @ 1eb18f4`（Phase 1 + Phase 2 + Phase 3A 全线 `PASS`，418 JVM + 8 真机测试全绿，0 警告）
- **参考源（只读）**：`D:\codex\BASS`（`lib/data/speech_config.dart`、`lib/data/ai/speech.dart`、`lib/core/speech.dart`、`lib/data/image_attachment.dart`、`lib/data/ai/media_probe.dart`、`lib/data/file_text.dart`、`lib/data/ai/wire.dart`、`lib/data/ai/schema.dart`、`test/pdf_capabilities_test.dart`）
- **定位**：在进入 Phase 3B UI 精装修之前，先将项目宪章（`D:\STmini\docs_archive\stmini_dart_docs\PRODUCT_CHARTER.md` 第三节）明确要求复用的 **BASS 四大成熟外围子系统**（① TTS 语音、② 图片压缩与清洗过滤、③ Office 文档解析器、④ 原生 PDF 多模态支持）移植到 STmini 原生 Kotlin 架构中，并在现有 Phase 3A 极简调试壳子里接通端到端真机入口。
- **架构红线**：
  - 严守 6 模块拓扑（`D:\STmini\stmini_android\docs\ARCHITECTURE_CHARTER.md`）：`:core-storage`、`:core-llm`、`:core-engine`、`:core-runtime` **严格只依赖 `:core-model`**，相互零依赖；`:core-runtime` 与 `:core-model` 保持 **0 Android 依赖**、**0 `java.io.File`/`Path` 暴露**。
  - 所有既有 `:core-model` 契约扩展均采用**向后兼容的新增类型或带默认值的接口默认方法/工厂重载**，绝不破坏既有 418 项测试语义。
  - 零第三方重型依赖（不引入 Apache POI / PDFBox / ExoPlayer 等巨型库）。
  - 永久排除清单（见 `D:\STmini\docs_archive\stmini_dart_docs\PRODUCT_CHARTER.md` 第 3.4 节：电纸书、小白OS、小白助手 Agent、云端任务下载、酒馆助手在线更新/Developer Tab、GPT-3 老旧后端）零触碰。

---

## 一、Batch 4.1 · 契约扩展（`:core-model`）+ Office 解析与图片清洗/附件存储（`:core-storage`）

### 1. `:core-model` 契约扩展（100% 向后兼容、不可变、零 `File`/`Path`）
- **`ByteIo.kt`（有界读取防护，闭合 P0-5）**：
  - 新增 `interface BoundedByteSource : ByteSource { suspend fun readUpTo(maxBytes: Long): ByteArray? }`（超限时在读取阶段累计达上限立即停止并返回 `null`，绝不在内存中分配超过 `maxBytes` 的缓冲）。
  - `ByteArraySource` 实现 `BoundedByteSource`（`if (content.size.toLong() > maxBytes) null else content.copyOf()`）。
  - `:app` 的 `SafByteSource` 实现 `BoundedByteSource`，按调用方传入的业务上限（Office/文本 `2 MiB`、PDF `20 MiB`、图片源 `64 MiB`）在流式 64 KiB 分块读取阶段实时截断。
- **`MediaModels.kt`**（新增不可变值对象）：
  - `enum class AttachmentKind { IMAGE, PDF, DOCUMENT_TEXT }`
  - `data class ImageDimensions(val width: Int, val height: Int)`
  - `class SafeImageAttachment`（`bytes: ByteArray` 防御拷贝、`mimeType: String`、`width: Int`、`height: Int`、`converted: Boolean`）
  - `data class ExtractedDocumentSample(val text: String, val usedChars: Int, val omittedChars: Int, val sourceFormat: String)`
  - `data class ChatAttachmentRef(val attachmentId: String, val kind: AttachmentKind, val mimeType: String, val fileName: String, val sizeBytes: Long, val fallbackText: String, val width: Int? = null, val height: Int? = null)`（写入持久化 `ChatMessage` 的轻量元数据引用）
  - `class PendingUserAttachment private constructor(...)`（**严格不可变常规类，非 `data class`**，通过 `PendingUserAttachment.of(...)` 工厂构造：构造时对传入 `ByteArray` 执行防御拷贝，内部私有持有 `bytes: ByteArray?`，对外仅暴露 `fun copyBytes(): ByteArray? = bytes?.copyOf()` 与 `val sizeBytes: Long`，`IMAGE`/`PDF` 携带已清洗校验字节副本，`DOCUMENT_TEXT` 携带不可变 `extractedText: String?`；单测断言外部修改原数组或 `copyBytes()` 返回值均不改变对象状态）
  - `class LlmAttachmentPart private constructor(...)`（不可变常规类，支持两种构造形态：① 轻量持久化引用 `attachmentId: String` + `sizeBytes: Long` + `base64Data: String? = null`；② 单测/内联形态 `base64Data: String`；均含 `kind: AttachmentKind`、`mimeType: String`、`fileName: String`、`fallbackText: String`）
  - `data class ModelCapabilities(val visionOverride: Boolean? = null, val pdfOverride: Boolean? = null)`
  - `data class ResolvedModelCapabilities(val vision: Boolean = false, val pdf: Boolean = false)`
- **`LlmModels.kt`**（向后兼容扩展，闭合 P0-4 与不可变边界）：
  - `LlmMessage` 采用私有主构造（内部持有冻结后的 `val attachments: List<LlmAttachmentPart>`）+ 公开次构造 `constructor(role: String, content: String, name: String? = null, attachments: List<LlmAttachmentPart> = emptyList())`（内部统一经 `freezeList(attachments)` 复制冻结），同时**完整显式保留原 `data class` 的全部公开 API 语义**：
    - `operator fun component1() = role`、`component2() = content`、`component3() = name`、`component4() = attachments`；
    - `fun copy(role: String = this.role, content: String = this.content, name: String? = this.name, attachments: List<LlmAttachmentPart> = this.attachments): LlmMessage = LlmMessage(role, content, name, attachments)`（强制经过 `freezeList`，绝不绕过冻结）；
    - 显式 `equals` / `hashCode` / `toString` 与原数据类语义一致；
    - 单测覆盖：`LlmMessage(role, content, name)` 解构（`val (r, c, n) = msg`）、`copy(attachments = mutableList)` 后修改原 `MutableList` 不影响新消息、`equals`/`hashCode`/`toString` 兼容性；
  - `AiPoolEntry` 增加 `val capabilities: ModelCapabilities = ModelCapabilities()`；
  - `ResolvedExecutionTarget` 增加 `val capabilities: ResolvedModelCapabilities = ResolvedModelCapabilities()`（由 `ModelConfigResolverImpl` 按协议 + 模型 + 手动覆写计算并随每个目标下发到 `OkHttpLlmClient`）。
- **`Facades.kt`**（向后兼容扩展，闭合 P0-1）：
  - `ChatFacade` 新增带默认实现的重载：
    ```kotlin
    suspend fun sendUserMessage(
        chatId: ChatId,
        text: String,
        clientMessageId: String,
        attachments: List<PendingUserAttachment>,
    ): DomainResult<MessageId> = sendUserMessage(chatId, text, clientMessageId)
    ```
    既有 `sendUserMessage(chatId, text, clientMessageId)` 100% 保持兼容。
- **`SpeechModels.kt`**（新增）：
  - `enum class TtsEngineKind { SYSTEM, OPENAI_COMPATIBLE }`
  - `enum class AutoSpeakMode { OFF, VOICE_ONLY, ALL }`
  - `enum class SpeechAuthMode { BEARER, X_API_KEY }`
  - `class SpeechConfig`（`engine`, `autoSpeak`, `voiceBubbles`, `baseUrl`, `speechPath`, `model`, `voice`, `speed` clamp `0.25..4.0`, `instructions`, `authMode`, `secretRef`, `hasApiKey`；当 `baseUrl` 非空时校验仅允许 `http`/`https`、无 userInfo/query/fragment）
  - `data class SpeechPlaybackState(val messageId: MessageId?, val loading: Boolean, val playing: Boolean, val errorMessage: String?)`
  - `class SpeechAudioPayload(bytes: ByteArray, val format: String, val mimeType: String)`（防御拷贝）
- **`Ports.kt`**（新增端口，严格遵守 `:core-engine` 只依赖 `:core-model`，闭合 P0-2）：
  - `interface ImagePlatformTranscoder { suspend fun decodeAndEncodeJpeg(sourceBytes: ByteArray, maxEdge: Int, maxOutputBytes: Int, qualities: List<Int>): SafeImageAttachment? }`
  - `interface ImageSanitizerPort { suspend fun sanitize(source: BoundedByteSource, fileName: String): DomainResult<SafeImageAttachment> }`
  - `interface DocumentExtractorPort { suspend fun extract(source: BoundedByteSource, fileName: String, maxChars: Int = 24_000): DomainResult<ExtractedDocumentSample> }`
  - `interface MediaAttachmentStore { suspend fun put(attachmentId: String, bytes: ByteArray): DomainResult<Unit>; suspend fun get(attachmentId: String): DomainResult<ByteArray?>; suspend fun delete(attachmentId: String): DomainResult<Unit> }`
  - `interface SpeechClient { suspend fun synthesize(config: SpeechConfig, text: String, voiceOverride: String? = null): DomainResult<SpeechAudioPayload> }`
  - `interface SpeechConfigRepository { val config: StateFlow<SpeechConfig>; suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig>; suspend fun clearEndpoint(): DomainResult<SpeechConfig> }`
  - `interface SpeechOutputAdapter { suspend fun stop(); suspend fun speakSystem(text: String, voice: String, speed: Double); suspend fun playAudioBytes(audio: SpeechAudioPayload); fun release() {} }`
  - `interface SpeechFacade { val config: StateFlow<SpeechConfig>; val playbackState: StateFlow<SpeechPlaybackState>; suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig>; suspend fun clearEndpoint(): DomainResult<SpeechConfig>; suspend fun preview(text: String): DomainResult<Unit>; suspend fun toggleMessage(chatId: ChatId, messageId: MessageId, text: String): DomainResult<Unit>; suspend fun stop(): DomainResult<Unit>; fun stopChat(chatId: ChatId) }`

### 2. `:core-storage` · 图片探测/清洗、Office 解析器与媒体附件存储
- **`MediaHeaderProbe.kt`**（1:1 对齐 BASS `lib/data/ai/media_probe.dart`）：
  - 纯字节无解码像素尺寸解析：PNG (`IHDR`)、GIF (`GIF87a`/`GIF89a`)、WebP (`VP8 `/`VP8L`/`VP8X`)、JPEG（跳过填充与熵表扫描 `SOF0..SOF15` 排除 `0xC4/0xC8/0xCC`，遇 `SOS 0xDA` 停止）；尺寸边界 `1..100_000`；
  - `isValidPdf(bytes)`：非空、大小 `<= 20 * 1024 * 1024`（`MAX_PDF_BYTES = 20 MiB`）、前 1024 字节内包含 `%PDF-` 魔数（兼容规范允许的前导 BOM/注释）。
- **`JvmImageSanitizer.kt`**（实现 `ImageSanitizerPort`，1:1 对齐 BASS `lib/data/image_attachment.dart`）：
  - 常量：`MAX_OUTPUT_BYTES = 5 * 1024 * 1024`、`MAX_SOURCE_BYTES = 64 * 1024 * 1024`、`MAX_EDGE = 1568`、`MAX_PIXELS = 100_000_000L`；
  - 先通过 `source.readUpTo(MAX_SOURCE_BYTES)` 有界读取（返回 `null` 直接报错 `image_source_too_large`）；
  - **原图直通路径**：同时满足 ① 扩展名（`.jpg/.jpeg/.png/.gif/.webp`）与文件魔数一致、② `MediaHeaderProbe` 尺寸合法且 `width <= 1568 && height <= 1568`、③ `bytes.size <= 5 MiB`、④ 经帧有效性验证（由 `ImagePlatformTranscoder` 或可选验证器验证首帧可解码，防伪装载荷）→ 保留原字节（含动图），`converted = false`；
  - **转码压缩路径**：否则调用 `ImagePlatformTranscoder.decodeAndEncodeJpeg(bytes, 1568, 5 MiB, listOf(90, 75, 55))`，失败返回 `DomainError.Validation("image_unsupported_or_too_large", ...)`。
- **`JvmOfficeDocumentExtractor.kt`**（实现 `DocumentExtractorPort`，1:1 对齐 BASS `lib/data/file_text.dart`）：
  - **有界输入**：先通过 `source.readUpTo(SAMPLE_MAX_BYTES)`（`2 MiB`）有界读取，超限立即返回 `DomainError.Validation("document_too_large", ...)`（闭合 P0-5）；
  - **Office/EPUB ZIP 防炸弹防线**：
    - 拒绝加密条目（general purpose bit 0）与含 `META-INF/encryption.xml` 的包；
    - 条目总数 `<= 2000`、拒绝重复条目名；
    - **实际解压流字节计数**：用受限流边解压边计实际读取字节（单条目 `<= 8 MiB`、总解压 `<= 16 MiB`），不盲信 ZIP header `size`，并完整读完条目触发 JDK `ZipInputStream` CRC32 校验；
    - XML 解析启用 `disallow-doctype-decl = true`、`external-general-entities = false`、`external-parameter-entities = false` 且前置拒绝包含 `<!ENTITY`；
  - **EPUB 严格路径穿越防护（闭合 P1-2）**：
    - 解析 `META-INF/container.xml` 的 `rootfile` 与 `manifest` 的 `href` 时，先 URL 解码并检查：拒绝绝对路径（以 `/` 开头）、拒绝反斜线 `\`、拒绝包含空段或规范化后以 `../` 开头 / 等于 `..` / 为空的路径，任何越界直接返回安全解析错误；
  - **4 种格式提取**：`.docx` (`word/document.xml` `<p>`/`<t>`)、`.xlsx` (`xl/sharedStrings.xml` + 按编号排序 `xl/worksheets/sheetN.xml`，输出超 `8 MiB` 熔断防共享表炸弹)、`.pptx` (`ppt/slides/slideN.xml`)、`.epub`（spine 章节去重、剥离 `<script>`/`<style>`）；
  - **通用纯文本采样与二进制探针**：复刻 `binaryFileExts` 黑名单 + 前 8192 字节控制字符占比 `> 2%` 判二进制拒绝 + UTF-8/ISO-8859-1 解码 + 超 `maxChars` 按 **70% 头 + `[... N characters omitted ...]` + 30% 尾** 采样。
- **`JvmMediaAttachmentStore.kt`**（实现 `MediaAttachmentStore`）：
  - 基于既有 `RecoverableBlobStore`（键空间 `media_att:<attachmentId>`）持久化已清洗的图片/PDF 字节，支持崩溃恢复、重开会话与 `regenerate`/failover 读取。

---

## 二、Batch 4.2 · 原生 PDF 多模态协议与 TTS 客户端（`:core-llm`）+ 聊天附件闭环与语音编排（`:core-engine`）

### 1. `:core-llm` · `models.dev` 现代化模型目录、能力解析、精确 Base64 预算准入、四大 Wire 协议与 TTS 客户端
- **`models.dev` 现代化模型目录（1:1 复刻 BASS `registry.dart` + `model_catalog.dart` + `catalog_file.dart`）**：
  - **`:core-model` 轻量扩展（Kotlin 源码/API 100% 向后兼容）**：
    - `RemoteModelInfo` 扩展可选默认值字段：`val maxOutputTokens: Int? = null`、`val vision: Boolean = false`、`val pdf: Boolean = false`、`val reasoning: Boolean = false`、`val video: Boolean = false`（保持既有 Kotlin 调用 `RemoteModelInfo(id, displayName, contextWindow)` 100% 源码兼容）；
    - 新增 `interface ModelCatalogCacheStore { suspend fun read(): String?; suspend fun write(serialized: String); suspend fun delete() }` 与 `data class ModelCatalogStatus(val source: String, val providerCount: Int, val modelCount: Int, val updatedAtEpochMs: Long?, val lastError: String? = null)`（零文件路径暴露）。
  - **`ModelCatalogRegistry.kt`（`:core-llm`）**：
    - 远端源：`https://models.dev/api.json`（30s 超时、响应体流式上限 `16 MiB`、复用 `PrivateRequestFilter`、`Mutex` / single-flight 防并发重复拉取）；
    - **14 天 TTL 紧凑 v4 缓存格式与损坏自动清除（1:1 对齐 BASS `encodeCatalogCache`/`decodeCatalogCache`）**：
      - 缓存版本 `v = 4`（同时兼容读取 `v = 3` 并自动忽略 `v <= 2` 过期结构）；v3 规范化缺省规则确定性对齐 BASS `registry.dart:128-140`：缺失 `limit.context`/`limit.output` 填 `0`、`reasoning` 缺省 `false`、`modalities == null` 时 `vision = (attachment == true)` 且 `pdf = false`、`video = false`；
      - 当 `restoreFromCache()` 读到损坏 JSON 或 `v <= 2` 过期缓存时，**显式调用 `cacheStore.delete()` 清除坏文件**，防止下次启动重复读到坏缓存；
      - 刷新失败时的确定性回退优先级：**若存在有效（即使超过 14 天 TTL 的）远端缓存，继续保留该缓存作为第一查找层、内置离线子集作为第二兜底层；若无有效缓存，直接使用内置离线子集**；
      - **取消与异常传播红线**：`restoreFromCache()` 与 `refresh()` 内部**永远优先重抛 `CancellationException` 与 `Error`**；仅捕获预期网络/I/O/解析 `Exception` 并记录脱敏 `lastError` 于 `ModelCatalogStatus`，**绝不阻断或污染 `AppBootstrapState`**；
    - **内置离线精选子集（`BundledModelCatalog.kt`）**：收录 BASS `model_catalog.dart` 中 OpenAI / Anthropic / Google / DeepSeek / OpenRouter 等核心主流模型及其精确 `context`、`maxOutput`、`vision`、`pdf`、`reasoning`、`video` 元数据，保证离线冷启动或 `models.dev` 拉取失败时依然开箱即用；
    - **两段式精准查找与中转站权威匹配（1:1 对齐 BASS `_lookupIn` + `_matchModelId`）**：
      1. 按 provider 精确名 / 别名（`google`/`gemini`、`alibaba`/`qwen`/`dashscope`、`zhipuai`/`glm`、`moonshotai`/`kimi`、`xai`/`grok`、`openai`/`anthropic`/`deepseek`/`openrouter`/`siliconflow` 等）在远端缓存查找，未命中再查内置子集；
      2. 对中转站/自定义聚合商（provider key 不在目录中）：对 `modelId` 剥离斜杠前缀（如 `openai/gpt-4o`）与尾部 `-latest` 后按精确 dash-token 匹配（绝不把 `gpt-5-unknown` 模糊匹配成 `gpt-5`），**优先采用官方厂商权威条目**（provider key 匹配或 `api` host 匹配厂商域名）而非中转限流条目；
    - **`fetchModels()` 自动 `enrich`**：`OkHttpLlmClient.fetchModels()` 拉回远端模型后自动用 `ModelCatalogRegistry.enrich(...)` 补全展示名、`contextWindow`、`maxOutputTokens`、`vision`、`pdf`、`reasoning`、`video`；
    - **自动模式实时跟随远端更新**：当 `refreshCatalog()` 更新了 `models.dev` 缓存，未手动覆写的模型立即跟随新目录的 `vision`/`pdf` 能力（1:1 对齐 BASS `pdf_capabilities_test.dart` 的 `"automatic capability follows changes to the catalog"`）。
- **`ModelCapabilityResolver.kt`（闭合 P0-4，与 `ModelCatalogRegistry` 深度联动）**：
  - **三层能力解析优先级**：① 用户手动覆写（`AiPoolEntry.capabilities.visionOverride` / `pdfOverride`，永久随配置持久化，刷新模型列表不覆盖）> ② `ModelCatalogRegistry` 远端 `models.dev` 缓存 > ③ `BundledModelCatalog` 内置离线子集；
  - **协议门控与默认/覆盖规则（精确对齐 OpenAI/Anthropic/Gemini 官方契约及 BASS `schema.dart:1029-1037`）**：
    - **`OPENAI_COMPATIBLE` + `RESPONSES`**（1:1 对齐 BASS）：支持官方 `input_file`（`data:application/pdf;base64,...`）；默认跟随 `models.dev`/离线目录的 `pdf` 能力，`pdfOverride = true/false` 可按模型池项覆盖；
    - **`OPENAI_COMPATIBLE` + `CHAT_COMPLETIONS`**（1:1 对齐 BASS `schema.dart:1029-1037` & `wire.dart:339-345` 与 OpenAI 官方 Chat Completions PDF 输入契约）：支持官方 `{"type":"file","file":{"filename":...,"file_data":"data:application/pdf;base64,..."}}`；默认仅当 `models.dev`/离线目录明确标记该模型 `modalities.input` 含 `"pdf"` 时放行（非 PDF 模型如 `gpt-4`、`o3-mini`、`deepseek-*` 等一律默认关闭），且支持按模型池项通过 `pdfOverride = false` 对不兼容 `type:"file"` 的第三方中转网关关闭并无损降级为 `fallbackText`，或通过 `pdfOverride = true` 显式开启；单测分别覆盖 `CHAT_COMPLETIONS` 与 `RESPONSES` 的默认放行、非 PDF 模型默认拒绝、`pdfOverride = false` 降级与 `pdfOverride = true` 开启；
    - **`ANTHROPIC`**（1:1 对齐 BASS）：支持官方 `type: "document"` + `base64` `application/pdf`；默认跟随目录，`pdfOverride` 可覆盖；
    - **`GEMINI`**（STmini 扩展能力，明确标注非 BASS `wire.dart` 原生逻辑）：支持 Gemini 官方 `generateContent` `inlineData`（`mimeType: "application/pdf"`）；默认跟随目录（排除 `*-image` 等非 PDF 模型），`pdfOverride` 可覆盖；
    - 协议门控保持可独立扩展，任何未知/不支持 PDF 的协议均拒绝 PDF 放行，手动覆写不可越过协议门控；
  - `ModelConfigResolverImpl` 注入 `ModelCatalogRegistry`（默认使用内置离线子集，零破坏既有单测），在构建每个 `ResolvedExecutionTarget` 时动态解析并写入 `target.capabilities`。
- **`AttachmentBudgetAdmission.kt`（闭合 P0-3 & P0-4 与目标级懒加载）**：
  - **精确对齐 BASS `wire.dart:162-184` 单位**：`ATTACHMENT_BUDGET_BASE64_CHARS = 28 * 1024 * 1024`（统计编码后的 **ASCII Base64 字符长度**，确保 20 MiB 原始 PDF 编码后约 `26.7 MiB` 可合法准入，且给 32 MiB 请求体留出 `>= 4 MiB` JSON 与文本余量）；
  - **严格按当前 `target.capabilities` 先门控、再按时间正序计预算与懒加载编码**（绝不做目标无关的提前丢弃）：
    1. 遍历 `messages` 及其 `LlmAttachmentPart`：首先判定 `targetCaps`（`IMAGE` 需 `targetCaps.vision`，`PDF` 需 `targetCaps.pdf`），**目标不支持的附件直接降级为 `fallbackText` 且绝不扣减预算**；
    2. 对目标支持的附件：若为内联 `base64Data`，检查 `base64Data.length <= remaining`；若为轻量持久化引用，先校验 `sizeBytes in 1L..MAX_PDF_BYTES` 并计算精确预计 Base64 长度 `((sizeBytes + 2L) / 3L) * 4L <= remaining`，通过后再从注入的 `MediaAttachmentStore.get(attachmentId)` 加载字节、核对实际字节长度合法且实际 Base64 长度 `<= remaining` 再编码准入并扣减 `remaining`（缺失或超预算优雅降级为 `fallbackText`）；
  - **Failover 每次重算**：`OkHttpLlmClient` 注入可选 `mediaAttachmentStore: MediaAttachmentStore? = null`；在 `stream` 循环每个 `target` 调用 `prepareRequest(target, request)` 时，**基于当前 `target.capabilities` 实时执行 `AttachmentBudgetAdmission.admit(request.messages, target.capabilities, mediaAttachmentStore)`**，确保“较早的 20 MiB 不支持 PDF + 较晚的 2 MiB 支持图片”不会因 PDF 挤掉图片，且 failover 切换目标能力时图片/PDF 均可按新目标完整重新准入。
- **`OkHttpLlmClient.kt` 四大协议多模态编码**：
  - **OpenAI Chat Completions**（1:1 对齐 BASS）：含附件时 `content` 为数组：`text`、`image_url`（`data:<mime>;base64,<b64>`）、`file`（`{"type":"file","file":{"filename":...,"file_data":"data:application/pdf;base64,<b64>"}}`）；
  - **OpenAI Responses**（1:1 对齐 BASS）：`input_text`、`input_image`、`input_file`（`{"type":"input_file","filename":...,"file_data":"data:application/pdf;base64,<b64>"}`）；
  - **Anthropic Messages**（1:1 对齐 BASS）：`text`、`image`（`base64` source）、`document`（`{"type":"document","source":{"type":"base64","media_type":"application/pdf","data":...}}`）；
  - **Gemini `generateContent`**（STmini 扩展，基于 Gemini 官方 `inlineData` 规范）：`parts` 中追加 `{"inlineData":{"mimeType":<mime>,"data":<b64>}}`；
  - 脱敏请求日志只记录附件计数与类型，严禁输出 Base64 原文。
- **`OkHttpSpeechClient.kt`**（实现 `SpeechClient`，1:1 对齐 BASS `data/ai/speech.dart`）：
  - 独立于对话 Provider 池，请求 `${baseUrl}${speechPath}`（默认 `/audio/speech`），认证支持 `Bearer` / `x-api-key`，复用 `PrivateRequestFilter`（SSRF 保护）与 `SecretStore`；
  - 请求体：`model`、`input`、`voice`、`response_format`、`speed`（`!= 1.0` 时下发且 clamp `0.25..4.0`）、`instructions`（非空时下发）；
  - 响应校验：流式限额读取上限 `16 MiB`；空字节报错；**200 状态码但首个非空白字节为 `{` 或 `[`** 时解析 JSON 错误体并剥离密钥后返回 `DomainError.LlmFailure`。

### 2. `:core-engine` · 聊天附件全链路闭环与语音播放抢占编排
- **聊天附件端到端闭环（闭合 P0-1 & P0-2）**：
  - **`AttachmentIngestService.kt`**（仅依赖 `:core-model` 端口 `ImageSanitizerPort` / `DocumentExtractorPort`，绝不直接依赖 `:core-storage`）：统一 `prepareAttachment(source: BoundedByteSource, fileName: String, mimeHint: String?)` → 图片走 `ImageSanitizerPort`；PDF 校验 `%PDF-` 与 `<= 20 MiB`；Office/文本走 `DocumentExtractorPort`。
  - **`ChatFacadeImpl.kt` 全链路打通**：
    1. `sendUserMessage(chatId, text, clientMessageId, attachments)`：
       - 对于 `DOCUMENT_TEXT` 附件：将提取的带文件名头文本（`[Attachment: <fileName>]\n<extractedText>`）安全拼入用户消息正文（并记录轻量元数据），确保历史可见与可编辑；
       - 对于 `IMAGE` / `PDF` 附件：为每条附件生成唯一 `attachmentId`，通过注入的 `MediaAttachmentStore.put(attachmentId, bytes)` 持久化字节，并将 `List<ChatAttachmentRef>` 序列化存入 `ChatMessage.extra` 的命名空间键 `"stmini_attachments"`（**旧消息无该键时 100% 兼容，读取为空列表**）；
    2. **Prompt 历史组装与 `LlmRequest` 构造（轻量引用直传、零提前丢弃）**：在 `ChatFacadeImpl` 构建历史 `LlmMessage` 时，直接读取每条 `ChatMessage.extra["stmini_attachments"]` 并封装为轻量不可变 `LlmAttachmentPart` 引用（仅携带 `attachmentId`、`kind`、`mimeType`、`fileName`、`sizeBytes`、`fallbackText`，**不在 `ChatFacadeImpl` 中提前加载字节或按全局预算丢弃**），全部交由 `OkHttpLlmClient` 在获得每个 `target.capabilities` 后按目标能力与 `28 MiB` Base64 预算懒加载准入；
    3. **`regenerate` / `failover` 语义**：由于 `IMAGE`/`PDF` 附件引用已持久化在 `ChatMessage.extra` 且字节保存在 `MediaAttachmentStore`，重开会话、`regenerate` 或 `failover` 自动携带原附件并由 `OkHttpLlmClient` 按当前执行目标能力重新准入或降级；
    4. **分支安全的附件清理**：`deleteMessage` / `deleteSession` 时仅清理**确认不再被任何其他存活会话或分支消息引用**的 `attachmentId` blob（先检查剩余会话引用，避免 `forkBranch` 共享同一 `attachmentId` 时误删），清理失败不阻断删除主流程。
- **`SpeechFacadeImpl.kt`（闭合 P1-4 抢占语义）**：
  - `stop()` / `toggleMessage()` / `preview()` / `stopChat(chatId)` 的抢占协议：
    1. **无锁立即抢占**：先 `generation.incrementAndGet()`，立即 `activeJob?.cancel()`（同时触发协程取消，打断进行中的 HTTP 合成与等待），并调用 `adapter.stop()` 立即打断设备 TTS 或 `MediaPlayer`；
    2. **不持锁等待播放完成**：播放协程仅在短临界区切换状态，绝不在持有 `Mutex` 期间 `await` 整段朗读完成，确保新点击或切会话毫秒级抢占；
    3. 仅当 `myGen == generation.get()` 时才更新 `playbackState` 或上报错误，旧播放任务被取消时静默退出不污染新状态。

---

## 三、Batch 4.3 · Android 平台适配、崩溃安全持久化与极简调试接线（`:app`）

1. **`AndroidImageTranscoder.kt`（闭合 P1-1）**：
   - 全部在 `withContext(Dispatchers.IO)` 执行；
   - **乘法溢出与 OOM 熔断**：先读 bounds（API 28+ 通过 `ImageDecoder.OnHeaderDecodedListener` 读取 `info.size`；API 26–27 通过 `BitmapFactory.Options(inJustDecodeBounds = true)`），检查 `width > 0 && height > 0 && width.toLong() * height.toLong() <= 100_000_000L`（`Long` 乘法防 `Int` 溢出），否则立即中止返回 `null`；
   - **解码前降采样**：API 28+ 在 `OnHeaderDecodedListener` 中调用 `decoder.setTargetSize(targetW, targetH)`（`<= 1568`）；API 26–27 计算 2 的幂 `inSampleSize` 后再按需精确缩放至 `<= 1568`；核对实际输出尺寸 `<= 1568`；
   - 按 `[90, 75, 55]` 质量梯度 `Bitmap.compress(JPEG)`，首个 `<= 5 MiB` 返回；API 28+ 通过内存 `ImageDecoder.createSource(ByteBuffer.wrap(sourceBytes))` 解码（不持有可泄漏的文件描述符），所有中间/最终 `Bitmap` 产物在 `try/finally`（含取消与异常路径）中必调用 `recycle()`。
2. **`AndroidSpeechOutput.kt`（闭合 P1-4 & P1-5）**：
   - `TextToSpeech`：延迟初始化并挂起等待 `OnInitListener`，通过 `UtteranceProgressListener` 将 `onDone`/`onError`/`onStop` 桥接到 `CancellableContinuation`，`invokeOnCancellation` 立即调用 `tts.stop()`；
   - `MediaPlayer`：写入 `cacheDir/speech_tmp/<uuid>.<ext>`，挂起等待 `OnCompletionListener`/`OnErrorListener`，`invokeOnCancellation` 与 `finally` 必执行 `stop()`/`release()` 并删除临时文件；
   - 提供 `release()`，在容器销毁/退出时彻底释放 `TextToSpeech.shutdown()` 与 `MediaPlayer.release()`。
3. **`PersistentSpeechConfigRepository.kt` 与 `AppBootstrapHolder` 装配（闭合 P1-3 & P1-5）**：
   - **完整跨存储崩溃恢复事务与严格命名空间隔离（与 `PersistentAiConfigRepository` 同级，互不误删备份）**：
     - 共享 `AppBootstrapHolder` 构造的**同一把 `secretTransactionMutex`** 与同一个 `AndroidKeystoreSecretStore`（`TransactionalSecretBackupStore`）和 `RecoverableBlobStore`；
     - **备份命名空间严格隔离**：`TransactionalSecretBackupStore` 的备份 ID 按命名空间区分——AI 配置事务固定使用 `ai_<txId>`（同时兼容历史无前缀备份，但**绝不触碰** `speech_` 前缀），Speech 配置事务固定使用 `speech_<txId>`（对应文件 `tx_backup_speech_<txId>.enc`）；`listBackupIds(prefix: String? = null)` 支持按前缀枚举：`PersistentAiConfigRepository.recoverOnStartup()` **只枚举并清理自身命名空间（`ai_` 及历史无前缀且非 `speech_`）的孤儿备份**，`PersistentSpeechConfigRepository.recoverOnStartup()` **只枚举并清理 `speech_` 命名空间的孤儿备份**，而 `AndroidKeystoreSecretStore.rotateKey()` 检查 `listBackupIds(prefix = null)`（全局所有命名空间，有任一 pending 备份即阻止轮换）；
     - 使用独立事务日志键 `speech_config_tx_journal`、快照键 `speech_config_snapshot`、初始化标记 `speech_config_initialized`；
     - 4 步提交：`writeEncryptedBackup("speech_$txId", ...)` → `PENDING` journal → 写/删 Keystore + 原子写 `speech_config_snapshot` → `COMMITTED` + 删备份；
     - `recoverOnStartup()`：`PENDING` 事务按快照是否推进决定回滚恢复旧密钥或重放删除；无 TTS API Key 且引擎为 `SYSTEM` 时正常进入 `Ready`；若记录 `hasApiKey == true` 但 Keystore 缺失密钥或快照/日志损坏 → **严格 fail-closed 返回 `DomainError.IntegrityFailed`**；优先重抛 `CancellationException` 与 `Error`。
   - **`AppBootstrapHolder` 启动顺序与 `StminiAppContainer` 精确装配点**：
     1. `blob.recoverOnStartup()`；
     2. `hasPersistedData = blob.listKeys().any { it in setOf("ai_config_snapshot", "ai_config_initialized", "speech_config_snapshot", "speech_config_initialized") }`；
     3. `secret.initialize(hasPersistedData)`；
     4. `aiRepo.recoverOnStartup()` → `speechRepo.recoverOnStartup()`（任一失败进入 `AppBootstrapState.Failed`）；
     5. `secret.cleanupOldAliases()`（确保 AI 与 Speech 的 pending 事务和备份均已清理后才删旧 alias）；
     6. `StminiAppContainer` 接收并装配：`catalogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)`（容器级作用域，在 `close()` 中显式 `cancel()`）、`catalogCacheStore = FileModelCatalogCacheStore(File(dataDir, "ai-catalog-v4.json"))`（全部 `read`/`write`/`delete` 在 `Dispatchers.IO` 执行，原子写 `.tmp -> fsync -> rename`）、`modelCatalogRegistry = ModelCatalogRegistry(catalogCacheStore, okHttpClient, privateRequestFilter)`（在 `catalogScope` 中启动 `restoreFromCache()` + 后台静默 `refreshIfStale()`，失败仅更新 `ModelCatalogStatus.lastError` 绝不令 `AppBootstrapState` 进入 `Failed`，`CancellationException`/`Error` 按结构化并发传播）、`mediaAttachmentStore = JvmMediaAttachmentStore(blob)`、`imageSanitizer = JvmImageSanitizer(AndroidImageTranscoder())`、`documentExtractor = JvmOfficeDocumentExtractor()`、`attachmentIngestService = AttachmentIngestService(imageSanitizer, documentExtractor)`、`modelConfigResolver`（注入 `modelCatalogRegistry`）、`llmClient = OkHttpLlmClient(..., mediaAttachmentStore = mediaAttachmentStore, modelCatalogRegistry = modelCatalogRegistry)`、`chatFacade`（注入 `mediaAttachmentStore`）、`speechClient = OkHttpSpeechClient(secret, ...)`、`speechOutput = AndroidSpeechOutput(context)`、`speechFacade = SpeechFacadeImpl(speechRepo, speechClient, speechOutput)`，并暴露 `close()` 同步取消 `catalogScope` 与释放 `speechOutput.release()`。
   - **`PersistentAiConfigRepository` 向后兼容扩展**：同步序列化/反序列化 `AiPoolEntry.capabilities`（`visionOverride` / `pdfOverride`），旧快照缺少该字段时平滑默认为 `ModelCapabilities(null, null)`。
4. **现有 Phase 3A 调试壳子增量接线（不精装修）**：
   - **Chat**：输入栏新增「附带文件（图片/PDF/Office）」按钮（SAF `OpenDocument` → `BoundedByteSource` → `AttachmentIngestService` → 展示待发附件芯片 → 调用 `chatFacade.sendUserMessage(chatId, text, clientId, pendingAttachments)`）+ AI 消息操作区新增「朗读 / 停止」按钮；
   - **Settings**：新增独立卡片「语音朗读（TTS）」（L1 默认系统语音一键试听；切 API 模式后配置 URL/Key/Model/Voice/语速/试听并走 Keystore 持久化）；L2 高级区新增「`models.dev` 模型目录状态 + 一键刷新」以及模型池单项的 `Vision` / `PDF` 三态开关（自动跟随 `models.dev` / 强制开 / 强制关，并展示目录解析出的上下文窗口与能力标签）。

---

## 四、分层测试与出口标准
- **Batch 4.1（JVM 单测）**：`MediaHeaderProbeTest`、`JvmImageSanitizerTest`（原图直通动图、扩展名/魔数不符重编码、超 64 MiB 有界截断、90/75/55 梯度）、`JvmOfficeDocumentExtractorTest`（`.docx`/`.xlsx`/`.pptx`/`.epub` 真实提取、2 MiB 有界读取截断、ZIP 炸弹单条目 8 MiB / 总量 16 MiB / 加密条目 / `encryption.xml`、XXE `<!ENTITY`、EPUB `../`/绝对路径/`\` 越界拒绝、`.xlsx` 共享表炸弹熔断、70%/30% 文本采样与二进制探针）。
- **Batch 4.2（JVM 单测）**：`ModelCatalogRegistryTest`（1:1 复刻 BASS `pdf_capabilities_test.dart` 全套断言：v4/v3 缓存编解码、v2 过期缓存丢弃、`modalities.input` 独立解析 `image`/`pdf`、`attachment=true` 不误判为 PDF、中转站跨 provider 精确 token 匹配且权威厂商优先、不模糊猜测 `gpt-5-unknown`、手动覆写覆盖自动目录且刷新不丢失、远端目录更新后自动能力实时跟随、MockWebServer 拉取 `models.dev` 14 天 TTL 缓存命中与失败回退离线子集、16 MiB 流式限额）、`ModelCapabilityAndAttachmentWireTest`（协议门控 + 20 MiB PDF Base64 膨胀与 28 MiB Base64 预算时间正序准入 + **“较早的 20 MiB 不支持 PDF + 较晚的 2 MiB 支持图片”场景中图片正常准入且不加载 PDF 字节 + failover 切换目标能力时重新准入** + OpenAI Chat/Responses/Anthropic/Gemini 四大真实 HTTP 请求体 JSON 断言）、`OkHttpSpeechClientTest`（正常音频、speed clamp、instructions、200 JSON 伪装错误拦截与密钥脱敏、空响应、16 MiB 限流）、`ChatAttachmentE2ETest`（发送→持久化→重开会话→regenerate/failover 附件保留、分支共享附件防误删与旧消息兼容）、`SpeechFacadeTest`（无锁即时抢占、切会话停止、取消传播）。
- **Batch 4.3（JVM + 真机测试）**：`PersistentSpeechConfigRepositoryTest`（崩溃回滚、旧快照、clear、轮换互斥、损坏 fail-closed、无 key 时系统 TTS 可用、**以及“speech `PENDING` 备份存在时先执行 `aiRepo.recoverOnStartup()` 不会误删 speech 备份且随后 `speechRepo.recoverOnStartup()` 成功回滚/重放”的跨仓库隔离测试**）、`PersistentAiConfigRepositoryTest`（`capabilities` 往返与旧快照兼容）、真机 `AndroidImageTranscoderTest`（大图缩放、1 亿像素溢出拒绝、90/75/55 梯度与 Bitmap 回收）+ 保持既有全部 8 项真机测试全绿。
- **架构红线校验**：核心 4 模块只依赖 `:core-model`，0 Kotlin 编译警告，`git diff --check` 通过。
