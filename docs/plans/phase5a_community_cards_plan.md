# STmini Android · Phase 5A 设计方案：真实社区高级卡极限验收与 L2/L3 边缘兼容攻坚（v2.3）

- **版本**：v2.3（对齐 `StscriptExecutor.kt:138,231-233` 位置参数契约，将真机验收命令修正为 `/setvar hp 42`）
- **基线**：`D:\STmini\stmini_android` `main @ ba2e0a0`（Phase 1 + 2 + 3A + 4 全线 `PASS`，463 JVM + 12 真机测试全绿，0 警告）
- **定位**：在进入 Phase 5B（柏宝绘 1:1 画图子系统）与 Phase 6（全量二/三级编辑器素颜陈列）之前，扩充覆盖标准与非标准形态的社区高级卡验收矩阵，并在 JVM 与真机 `20435c17` Chromium 上逐卡压测、按第一性原则根治 L2/L3 边缘兼容缺口。
- **架构红线**：
  - 严守 6 模块拓扑（`D:\STmini\stmini_android\docs\ARCHITECTURE_CHARTER.md`）：`:core-storage`、`:core-llm`、`:core-engine`、`:core-runtime` **严格只依赖 `:core-model`**，相互零依赖（**严禁**通过 `testImplementation(project(":core-storage"))` 横向连接 `:core-runtime` 与 `:core-storage`）；`:core-model` 与 `:core-runtime` 保持 **0 Android / WebView / `File` 依赖**。
  - **沙箱安全不降级**：`sandbox="allow-scripts"`、opaque origin（`contentDocument === null`）、认证 `MessageChannel`、Native 绑定 `(chatId, messageId, swipeIndex, extensionId)`、SSRF/私网 DNS 拦截、禁止主框架跳转与跨源重定向等防线绝不松动。
  - 永久排除清单（`D:\STmini\docs_archive\stmini_dart_docs\PRODUCT_CHARTER.md` 第 3.4 节）零触碰。

---

## 一、Batch 5A.1 · 11 张验收卡清单、四层无损容错边界、能力等级迁移与 MVU/小白X 边缘加固

### 1. 11 张验收卡清单（明确区分 5 张既有社区样本 vs 6 张新增回归卡，无模块横向依赖）
静态 JSON 夹具按模块职责独立放置：`:core-storage` 负责真实容器（PNG/CharX/BYAF/JSON）编解码测试，`:core-runtime` 仅读取中立 JSON 夹具测试运行时语义，`:app` 负责端到端真机集成。

| # | 卡片名称 | 来源性质 | 原始格式 | 能力等级（精确对齐 `RuntimeImplementationsTest`） | 核心验证点 |
|---|---|---|---|---|---|
| 1 | `mvu_sample_card.json` | 既有社区基线样本 | JSON V2/V3 | **L3** | 保持既有 `RuntimeImplementationsTest` 断言零回归 |
| 2 | `tavern_helper_script_card.json` | 既有社区基线样本 | JSON | **L2** | 保持既有脚本树与变量桥断言零回归 |
| 3 | `th_probe_card.json` | 既有社区基线样本 | JSON | **L2** | 保持既有探测断言零回归 |
| 4 | `world_simulator_render_card.json` | 既有社区基线样本 | JSON | **L2**（能力集 `setOf("html_script")`） | 保持既有断言零回归 |
| 5 | `xiaobaix_chicago_world.json` | 既有社区基线样本 | JSON | **L3** | 保持既有小白X 世界书断言零回归 |
| 6 | `legacy_quirky_v1_v2_card.json` | 新增非标准回归卡（含 PNG 打包） | JSON + PNG | L0/L1 | UTF-8 BOM、未知扩展命名空间、`tags`/`alternate_greetings` 为 `null`、`character_book` 为 `{}`/`null`、多语言/Emoji |
| 7 | `charx_multi_asset_card.charx` | 新增程序化容器回归卡 | CharX V3 ZIP | L1 | `card.json` + `assets/icon/main.png` + 未知条目 `assets/other/meta.txt` + 卡内世界书 |
| 8 | `byaf_native_card.byaf` | 新增程序化容器回归卡 | BYAF ZIP | L1 | BYAF 原生角色/场景/未编辑 lore/扩展字段无损往返 |
| 9 | `mvu_nested_status_card.json` | 新增 MVU 深度回归卡 | JSON | L3 | 嵌套对象/数组索引/含点号与中文键名、`_.set`/`_.assign`/`_.unset`/`_.remove`、多块 `<UpdateVariable>` 顺序与失败原子性 |
| 10 | `th_full_bridge_card.json` | 新增 TH 综合交互回归卡 | JSON | L2/L3 | `TavernHelper` 兼容层、`tavern.worldbook.getByName`、`tavern.triggerSlash`、审批显式重提、`stmini:height` |
| 11 | `xbx_l3_external_card.json` | 新增小白X+外链回归卡 | JSON | L3 | `xbgetvar`/`xbsetvar`、分块 `varevent`、`CHAT_CHANGED`、外部 HTTPS CSS/Font/Image/受控外部 JS |

### 2. 四层无损容错边界（闭合 P0-06，零破坏上游严格校验测试）
严格分离 4 层表示：① **原始字节** → ② **原始 `RawJsonDocument`** → ③ **容错业务读取视图** → ④ **用户显式编辑产生的字段补丁**：
- **JSON & BOM**：
  - 保留 `CardValidator` 的严格校验逻辑与全部既有 `UpstreamTavernCardValidatorTest`、`UpstreamContainerParityTest` 测试零回归；
  - 仅在解析入口容错剥离前导 UTF-8 BOM（`\uFEFF`）与尾随空白（覆盖 JSON、PNG 内嵌 JSON、CharX/BYAF 内部 JSON）；
  - 业务读取视图对 `null` 的 `tags`/`alternate_greetings` 或 `{}`/`null` 的 `character_book` 提供安全默认视图，但**无编辑往返导出时严禁把原始 `null` 改写为 `[]` 或 `{}`**；仅当用户显式编辑对应字段时才按补丁更新。
- **PNG**：
  - 保留既有 `firstMatchingTextChunk()` 大小写不敏感匹配、`ccv3` 优先与**首个匹配元数据损坏即拒绝解析**的安全规则（仅在不存在 `ccv3` 时回退 `chara`）；未知 PNG chunk 的顺序与 payload 字节 100% 保持。
- **CharX / BYAF 与 Repository 持久化边界（闭合 P1-03）**：
  - 明确区分**容器原始字节保留**（PNG chunk / ZIP entry）与**JSON 语义字段无损保留**（经 `RawJsonDocument`）；
  - 通过完整持久化链路验证：**真实导入 → `JvmCharacterRepository` 持久化 → 重新创建 `JvmCharacterRepository` 重载 → 无编辑导出 / 仅编辑 `name` 导出 → 重新解析比对**，证明容错读取视图不会污染原始 `null`/未知字段，且未知 ZIP entry、PNG chunk 与 BYAF 原生角色/场景/未编辑 lore 均完整保留。

### 3. 能力等级兼容表与 MVU / 小白X 边缘语义冻结（闭合 P1-01 & P1-02）
- **能力等级模型（零破坏 `RuntimeImplementationsTest` 精确集合断言）**：
  - 严格保持既有 5 张基线样本的等级与 `capabilities` 集合完全不变（例如 `world_simulator_render_card.json` 保持 `L2` 与 `setOf("html_script")`）；
  - 外链资源观测仅在文档显式包含外部 HTTPS 资源标签（`<link href="https://...">` / `<script src="https://...">` / `<img src="https://...">` / `@font-face url(https://...)`）时记录（或通过独立扩展观测字段/仅对含实际外部资源引用的新样本生效，绝不破坏既有 5 张无外链资源标签样本的 `assertEquals` 精确集合）；**能力探测结果仅作展示与决策输入，绝不直接作为 Native 权限授予依据**。
- **MVU 与小白X 统一语义**：
  - `MvuService`：除既有 `_.set` / `_.assign` / `_.remove` 外，新增 **`_.unset` 作为 `_.remove` 的等价别名**；`TavernJson` 路径解析支持方括号转义/数组索引（如 `inventory[0].name`、`stats["a.b"]`）并明确区分 `null` 与键缺失；单个 `<UpdateVariable>` 块按顺序执行，解析/校验错误时原子回滚不写半状态；
  - 明确宏归属：小白X 宏为 `xbgetvar` / `xbsetvar`（含 YAML 变体），ST 原生宏为 `getvar` / `setvar`，二者互不混淆。

---

## 二、Batch 5A.2 · 三源 CSP 矩阵、外链统一生命周期、Card 专用 Shim、协议闭环与真机确定性离线压测

### 1. 三源逐指令 CSP 矩阵（闭合 P0-01 & P1-02）
以 `WebViewOriginPolicy.kt:36-45` 现有逐指令 CSP 为精确基线（`common = "default-src 'none'; base-uri 'none'; object-src 'none'; form-action 'none'; worker-src 'none'; connect-src 'none'"`），**绝不修改 `HOST_ORIGIN` 与 `VENDOR_ORIGIN`**，仅在 `CARD_ORIGIN` 的对应资源指令上按已授权外链域名（`$external`）精确追加：

| Origin | 精确逐指令 CSP |
|---|---|
| **`HOST_ORIGIN`** | `$common; frame-ancestors 'none'; script-src 'self' $VENDOR_ORIGIN; style-src 'self' 'unsafe-inline'; frame-src $CARD_ORIGIN; img-src 'self' blob:; media-src blob:` |
| **`VENDOR_ORIGIN`** | `$common; frame-ancestors 'none'` |
| **`CARD_ORIGIN`** | `$common; sandbox allow-scripts; frame-ancestors $HOST_ORIGIN; frame-src 'none'; script-src 'unsafe-inline' $VENDOR_ORIGIN ${if (externalScriptsAllowed) external else ""}; style-src 'unsafe-inline' $VENDOR_ORIGIN $external; img-src data: blob: $VENDOR_ORIGIN $external; media-src blob: $external; font-src $VENDOR_ORIGIN $external` |

### 2. 唯一策略数据源、显式白名单与多楼层重建恢复协议（闭合 P0-02、P0-A & P0-B）
- **唯一不可变策略源（`:core-model` 向后兼容扩展）**：
  - 在 `BridgeSecurityPolicy` 增加带默认值字段 `val allowExternalHttpsScripts: Boolean = false`（`BridgeSecurityPolicy.of(..., allowExternalHttpsScripts: Boolean = false)` 100% 兼容既有调用方）；
  - 同一份不可变 `BridgeSecurityPolicy` 快照贯穿 `HtmlRenderDecisionEngine`、`WebViewOriginPolicy.csp()`、`WebViewRequestInterceptor`、`WebViewExternalResources` 与 `ExtensionFacade.updateBridgeSecurityPolicy(policy)`，杜绝多层策略漂移。
- **统一默认拒绝 + 显式域名白名单语义**：
  - 修正 `HtmlRenderDecisionEngine` 与 `WebViewOriginPolicy.allowsExternal()` 完全一致：**必须同时满足 `allowExternalHttps == true` 且目标域名显式存在于 `allowedExternalHttpsHosts`（非空）**，空白名单一律拒绝；
  - 在 `Resources -> Extensions` 调试面板补充可编辑的「允许的外链 HTTPS 域名列表（逗号分隔）」与「允许外链脚本（高风险，默认关闭）」开关，并实时展示当前生效白名单与被拦截原因。
- **按重建原因冻结的多楼层恢复协议与淘汰维护规则（闭合 P0-B & P0-2）**：
  - `WebViewHostCoordinator` 将单一 `pendingRenderRequest` 升级为按 `floorId` 索引的有序映射 `activeFloorRequests: LinkedHashMap<String, WebViewRenderRequest>`（仅保存纯渲染输入描述，**绝不复用**旧 `proof`、`binding`、`FrameHandle`、`MessagePort` 或 `token`），并严格维护以下状态转换：
    - **显式移除**：用户或宿主移除指定 `floorId` 时，立即从 `activeFloorRequests` 删除对应记录；
    - **楼层淘汰与上限同步**：当 `FloorWindowPolicy` 淘汰旧楼层或达到总楼层上限时，同步删除被淘汰楼层的恢复记录，策略重建只恢复当前仍有效且符合 `FloorWindowPolicy` 上限的请求；
    - **同楼层替换**：同一 `floorId` 提交新渲染请求时覆盖旧记录，仅保留最新一份输入；
    - **渲染失败/拒绝**：因校验失败、能力不足或权限拒绝未能挂载的请求**不进入/立即移出** `activeFloorRequests`（禁止静默无限自动重试）；
    - **`security_policy_changed`**：保留当前聊天全部仍有效的 `activeFloorRequests`，执行旧 Host `clearCardsAndCloseAndRevoke()` 收回旧授权并到达 `CLOSED`，递增 `hostGeneration` 创建新 Host，待新 Host 到达 `READY` 后按原楼层顺序重新挂载；若策略连续快速变化，合并重建并**仅按最终有效策略恢复一次**；
    - **`chat_id_changed`**：立即清空旧聊天的 `activeFloorRequests` 与待渲染队列，执行旧 Host 关闭重建，**严禁跨聊天重放任何旧楼层卡片**；
    - **`chat_screen_detached`**：清理屏幕关联的临时渲染状态；
    - 策略收紧时在途外部 HTTP 请求通过 `Call.cancel()` 与代际校验立即失效，绝不污染新文档；单测与真机用例覆盖“先移除或淘汰一张卡再触发 `security_policy_changed`，被移除/淘汰的卡绝不复活”。

### 3. 外部资源安全与 Chromium 加载契约矩阵（闭合 P0-03、P0-A & P1-03）
外部代理（`WebViewExternalResources`）继续保持 `Proxy.NO_PROXY`、禁用自动重定向、**总请求预算最多 4 次尝试（最多 3 次同源重定向 + 1 次最终响应）**、单次尝试 3s 超时、DNS 公网 IP 钉扎、单资源 `4 MiB` 上限、Host 关闭/文档退役时取消在途 `Call`、禁止 WebView 直接联网回退。

| 资源类别 | 授权前提 | 允许 MIME | 代理生成受控响应头（绝不透传上游任意头/Cookie） |
|---|---|---|---|
| **既有媒体** | `allowExternalHttps && host in allowedHosts` | `image/png`, `image/jpeg`, `image/gif`, `image/webp`, `image/avif`, `audio/mpeg`, `audio/ogg`, `video/mp4`, `video/webm` | `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`（二进制） |
| **样式 CSS** | 同上 | `text/css` | `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`, `Access-Control-Allow-Origin: *`（`utf-8` 文本） |
| **字体 Font** | 同上 | `font/woff2`, `font/woff`, `font/ttf`, `application/font-woff2` | `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`, `Access-Control-Allow-Origin: *`（二进制，满足 Chromium 匿名字体 CORS 要求） |
| **外部 JS（经典脚本）** | **独立显式授权**：`allowExternalHttps && host in allowedHosts && allowExternalHttpsScripts`（默认 `false`，**绝不默认继承普通媒体信任**） | `application/javascript`, `text/javascript` | **不设置 `Access-Control-Allow-Origin`**（仅返回 `X-Content-Type-Options: nosniff`, `Cache-Control: no-store`，`utf-8` 文本）——利用 Chromium 标准规范：**`<script src="...">` 经典脚本为 no-cors 请求可正常加载执行，而 `<script type="module" src="...">` ES Module 脚本强制要求 CORS 响应头，在 opaque origin 下必然被 Chromium 原生拦截拒绝**，从而形成可确定性真机验证的“放行经典 JS、拒绝跨源 Module JS”真实安全边界！ |
| **`image/svg+xml` / `text/html` / 其他** | **明确拒绝** | 拒绝 | 代理拦截不返回内容 |

### 4. Card 专用 Shim、双程序边界与初始化事件时序（闭合 P0-04）
- **严格分离 Host 与 Card**：将 `WebViewBootstrapBuilder` 中的公共 `createClient(...)` 与 Card 专用 `installCardCompatApi(...)` 彻底拆分——社区卡兼容全局对象（`TavernHelper` 兼容方法、`triggerSlash` / `STscript`、`XiaobaiX` / `eventOn` / `eventOff`）**仅安装在 `cardHtml()` 的 opaque Card 文档中，绝不注入受信任 `HOST_ORIGIN`**；
- **复用既有高度链**：直接沿用 `cardHtml()` 既有的 65ms 节流 `ResizeObserver` / `MutationObserver` → `stmini:height`，严禁重复安装第二套监听器；
- **修正激活与积压事件投递顺序**：
  - `StminiWebViewHost` 收到 `activate` 后，**先完成 `NativeFrameSession` 绑定并向 iframe 发送 `binding` 消息，再调用 `session.markReady(frame)` 触发 `XiaobaiContextBridge` 积压事件 drain**；
  - `XiaobaiContextBridge.EVENT_NAMES` 补齐 `CHAT_CHANGED`；
  - Card 初始化 `binding` 到达前的 API 调用在卡内有界队列暂存（上限 32 条），`binding` 到达后按序发送，文档销毁或 10s 初始化超时则全部 reject；严禁以普通 DOM 自定义事件作为 Native 认证依据。

### 5. TavernHelper、STscript 分级授权与审批显式重提闭环（闭合 P0-05、P0-C & P1-04）
- **冻结新增完整 Wire Method 名称（`tavern.` 前缀统一路由到 `TavernHelperRouter`）**：
  - `tavern.worldbook.getByName`（按名称解析，0 命中返 `NotFound`，重名歧义返 `Validation("ambiguous_worldbook_name", ...)`，继续保留 `worldbook_id` 精确查找）；
  - `tavern.triggerSlash`（受控 STscript 执行入口，经 `:core-model` 回调端口由 `StminiAppContainer` 注入既有 `StscriptExecutor`）。
- **`tavern.triggerSlash` 严格命令分类、递归闭包 AST 扫描与最小权限门控（闭合 P0-C & P0-1，严禁单一通用权限开放全部宿主操作）**：
  - 执行前解析完整 `StscriptProgram` AST，**递归深度遍历所有管道命令、命名/位置参数中的内嵌闭包、以及条件/循环语句（如 `/if`、`/times`、`/run` 等）的全部子闭包 `StscriptProgram` 正文与默认参数闭包**，将所有可执行路径全部纳入最高权限计算：
    1. **安全只读/纯计算命令**（如 `/echo`、`/getvar`、`/getglobalvar`、`/len`、`/pass` 及纯控制流包装 `/if`、`/times` 在其全部子闭包仅含只读命令时）→ capability `stscript.read`；
    2. **受控变量/消息写命令**（如 `/setvar`、`/addvar`、`/flushvar`、`/send`、`/sendas`、`/hide`、`/unhide`）→ capability `stscript.write_chat`（强制经 `ExtensionApprovalStore` 审批，且作用域严格绑定 Native 注册的 `(chatId, messageId, swipeIndex, extensionId, scopeEpoch)`）；
    3. **禁止/未识别/动态命令**（包括删除角色、删除聊天、修改预设/全局设置、创建/修改角色、动态命令调用如 `/run` 动态名及一切未列入上述白名单的命令）→ **无论出现在顶层还是任意深度的嵌套闭包或条件分支中，授权前即整段脚本一律拒绝（`DENIED("stscript_command_forbidden")`），副作用计数严格为 0，绝不因授予 `stscript.write_chat` 而开放**；
    4. 补齐嵌套闭包反例单测与真机验证（例如 `/if ... {: /deletechat :}` 或 `/times 1 {: /delchar :}` 在已授予 `stscript.read` 或 `stscript.write_chat` 时仍被整段拒绝且副作用计数为 0）。
- **变量读写 `baseRevision` 与冲突处理（闭合 P1-04）**：
  - `TavernVariableService` 中数字消息索引到 Native 权威 `MessageId` 的映射由 Native 侧按当前会话快照只读解析；写入携带 `baseRevision` 并在版本冲突时返回 `CONFLICT` + 最新权威 revision，所有写入授权仍以 Native 注册信息为唯一权威。
- **`CHAT_CHANGED` 事件闭环（闭合 P1-04）**：
  - 由 `StminiWebViewHost` / `ChatViewModel` 在会话切换后经 `XiaobaiContextBridge` 生产 `CHAT_CHANGED` 事件，仅投递给当前新会话新 epoch 的已激活目标 frame，沿用 `eventId` 幂等去重与重建后队列重置规则。
- **冻结审批续办协议（显式重提模式）**：
  1. 未授权请求返回 `APPROVAL_REQUIRED(approvalRequestId)` 并结束当前 JS Promise；
  2. UI / 测试调用 `extensionFacade.resolveApproval(requestId, allow, persist, expectedRevision)`；
  3. 审批拒绝后再次提交同一操作仍返回 `APPROVAL_REQUIRED`（生成新请求）或明确拒绝状态且副作用计数保持 0；审批通过后由客户端显式重新提交：
     - `persist = false`（一次性授权）：原子消费一次并产生且仅产生一次受控副作用，第二次请求再次返回 `APPROVAL_REQUIRED`；
     - `persist = true`（当前进程内同 `(frameId, runtimeId, scopeEpoch, capability)` 持续授权，明确标注不跨进程持久化）：仅对已授权的该具体 capability 放行，撤销或重建 epoch 后立即失效。

### 6. MI 6X（`20435c17`）确定性离线真机压测设计（闭合 P0-07、P0-A、P0-B & P1-04）
在 `:app` 内为 `StminiWebViewHost` 增加可注入的测试边界：`dnsResolver: WebViewDnsResolver` 与 `externalTransport: WebViewExternalResources.Transport`（生产默认走真实系统 DNS 与真实 OkHttp，**绝不放宽网络安全、绝不放行回环 IP、绝不关闭证书校验、绝不给 Host 增加特权读 DOM 接口**），继续严格保持 `contentDocument === null`。

新增 `CommunityCardRealDeviceSuiteTest`（全部使用本地静态测试资产，0 外部网络依赖，每项用例结束强制销毁 Host、恢复策略与清理审批）：
1. **MVU 状态栏真机闭环**：加载真实 MVU 状态栏卡 → 卡内 JS 经 `window.TavernHelper.insertOrAssignVariables` 写入嵌套变量、经 `getVariables` 回读并更新 DOM → 卡内通过已认证通道上报观测结果 + Native 侧独立回读 `ScopedVariableRepository` 核对一致 + 断言 `HeightReportTracker` 收到合法高度更新；
2. **审批显式重提 + STscript 最小权限真机闭环**：
   - 卡内 JS 经 `window.TavernHelper.triggerSlash("/setvar hp 42")`（对齐 `StscriptExecutor.kt:138,231-233` 位置参数契约、无外部 LLM 请求的确定性写操作）→ 首次返回 `APPROVAL_REQUIRED` 且变量/副作用计数 = 0 → 拒绝后重提仍不生效（副作用计数 = 0）→ 一次性允许后重提成功（副作用计数 = 1，Native 回读 `hp == 42`），二次调用再次返回 `APPROVAL_REQUIRED` → 持续允许后连续放行，撤销/重建 epoch 后失效；
   - 同期断言：即便授予 `stscript.write_chat`，卡内调用高危命令（如删除聊天/角色）仍被直接 `DENIED`；
3. **多楼层策略重建恢复 + 切换聊天防重放真机隔离**：
   - 同一聊天挂载 `floor-1` 与 `floor-2` 两张真实卡互不串扰 → 触发 `security_policy_changed` 重建 → 断言旧 Host `isDestroyed == true`，新 Host `READY` 后 **`floor-1` 与 `floor-2` 两张卡均自动恢复并可正常交互**；
   - 随后触发 `chat_id_changed` 切到 Chat B → 断言旧 frame 请求被拒绝、**两张旧卡均不会被重放到 Chat B**、Chat B 新卡正常 READY 与读写；
4. **L3 外链开关真机真实加载效果验收（含经典 JS vs Module JS、私网 DNS 零传输）**：
   - 测试 DNS 将 `cdn.example.test` 解析为受控公网 IP（`93.184.216.34`），将 `private.example.test` 解析为私网 IP（`127.0.0.1` / `10.0.0.1`）；测试 `Transport` 返回静态 CSS / 合法字体 / PNG / 经典 JS / ES Module JS / 非法 `text/html`：
     - 外链关闭时：零外部传输、CSS 未生效、JS 未执行；
     - 开启外链 + 白名单（`allowExternalHttpsScripts = false`）：CSS `getComputedStyle` 生效、图片 `naturalWidth > 0`、字体 `document.fonts` 加载成功、经典 JS 与 `text/html` 均被拦截；且请求 `private.example.test` 时 **`Transport` 调用次数严格为 0**；
     - 显式开启 `allowExternalHttpsScripts = true`：经典 `<script src="...">` 实际执行并上报结果，而 `<script type="module" src="...">`（无 CORS 头）与 `text/html` 均未产生执行效果；
     - 再关闭外链：Host 自动重建、旧代际响应不污染新文档、再次零外部传输且样式/脚本失效。

---

## 三、分层测试与出口标准
- **Batch 5A.1（JVM 单测）**：`:core-storage`（11 张卡无损往返、BOM、PNG `ccv3` 损坏拒接与缺失回退、CharX/BYAF 编辑与未知 entry/chunk 保留、Repository 重载往返）+ `:core-runtime`（11 张卡能力探测兼容表、MVU `_.unset`/嵌套路径/原子回滚、小白X `xbgetvar`/`varevent`/`CHAT_CHANGED`、STscript 递归闭包权限扫描反例）。
- **Batch 5A.2（JVM + 真机测试）**：`:app:test`（三源 CSP、空白名单拒绝、策略变更自动重建、外部资源头与脚本独立授权、Card 专用 Shim 隔离）+ `:app:connectedDebugAndroidTest`（`CommunityCardRealDeviceSuiteTest` 全 4 大真机场景全绿 + 既有 12 项真机测试全绿）。
- **架构红线校验**：核心 4 模块只依赖 `:core-model`（含 test 依赖零横向耦合），0 Kotlin 编译警告，`git diff --check` 通过。
