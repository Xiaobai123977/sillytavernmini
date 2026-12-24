# SillyTavern / 酒馆助手 / 小白X 社区运行时语义对账

> 对账范围：`D:\STmini\sillytavern`、`D:\STmini\fixtures\real-repos\JS-Slash-Runner`、`D:\STmini\fixtures\real-repos\LittleWhiteBox` 与 `D:\STmini\stmini_android`。本文件记录真实源码对照，不是某一张卡的特判清单。

## 参考实现与结论

| 管线 | 原版语义（逐文件核对） | STmini 原状 | 根治方案 / 当前落地 |
|---|---|---|---|
| 正则四象限、宏、楼层深度 | `public/scripts/extensions/regex/engine.js#getRegexedString` 以 `markdownOnly/promptOnly` 的 `modeMatches` 为准；两者都为 false 时只在非 markdown、非 prompt 模式运行。`script.js` 显示阶段传 `isMarkdown:true` 和 `depth=messages.length-index-1`；prompt 阶段传 `isPrompt:true` 和历史深度，续写额外少一层。 | 引擎已经有四象限、宏替换、min/max depth，但 prompt 历史误用默认普通模式；显示层直接使用持久化原文，因此 `<StatusPlaceHolderImpl/>` 不会被角色卡正则替换。 | `RegexApplyOptions` 保留原版 `modeMatches`；`ChatFacadeImpl` 的 prompt 历史按 0-based 楼层深度执行 `isPrompt` 正则，显示新增不改落盘的 `renderMessagesForDisplay`，按真实历史深度执行 `isMarkdown` 正则和宏。全局正则与 `data.extensions.regex_scripts` 合并，顺序保持全局后卡内置。 |
| 正则 replacement / 宏 | ST 支持 JS `/pattern/flags`、`$1`、命名组、`{{match}}`、trimStrings、`substituteRegex`，宏包含 `{{char}}`、`{{user}}`、`{{random::...}}` 等。 | JVM 正则翻译、replacement、宏核心已有，未应用于显示首次问候。 | 保留核心实现并接入显示；新增回归契约覆盖模式、深度、命名组、转义宏。 |
| 世界书绑定、角色卡 `character_book` | `world-info.js` 先扫描角色卡嵌入书与全局/角色/聊天绑定书，递归扫描后按 position 分桶；`before_char/after_char`、AN top/bottom、EM top/bottom 和 `@D` 历史深度均参与 prompt。 | 角色卡与绑定书已被扫描，递归/预算/键匹配已存在；但 prompt assembler 只消费 before/after，`atDepth`、AN、EM 桶被计算后丢弃。 | `PromptInputs` 增加深度注入和 AN/EM 桶；`PromptManager` 将 `@D` 按 `D=0` 在最后一条历史后插入，并保留 role；before/after 桶接入系统 prompt。角色卡、全局、角色绑定、会话绑定和 persona worldbook 仍走统一扫描，不写特例。 |
| 混合内容与前端渲染判定 | JS-Slash-Runner 的 iframe renderer 支持 HTML 代码块与动态内容；LittleWhiteBox 的 iframe renderer / 变量模块把代码块、`details` 和脚本型 UI 当可交互内容。社区卡常用无语言围栏、`html/htm/text/xml`、doctype/html/body/style/script/iframe/canvas/details，以及正则把占位符生成成围栏或裸 HTML。 | 原提取器只识别 html/htm 或无标签围栏中的少数标签，裸完整 HTML 只识别 `<html>` 文档；导致部分非标准前端源码裸显示。 | 扩展判定标签至 head/body/style/script/details/iframe/canvas/svg，并增加仅在整段以 HTML 容器开始且完整闭合时提取的裸片段规则；普通正文与非 HTML 代码块仍保留。一个楼层多个 HTML 块合并到同一 iframe，多楼层仍按渲染深度保留最新可渲染楼层，宿主不为每块重复建 WebView。 |
| iframe 初始上下文与握手 | JS-Slash-Runner iframe 在初始化时可读当前消息、最后消息、chatId、角色/用户及变量上下文；同步 IIFE 可能在握手第一毫秒调用 API。 | 原卡 API 仅在 binding 后可发送，首毫秒请求直接抛 `Card bridge is unavailable`；没有 `window.__STMINI_INIT__`；脚本不是从卡的 `extensions.tavern_helper.scripts` 运行。 | `cardHtml` 在任何卡脚本执行前内嵌 `window.__STMINI_INIT__`（current/last 0-based、chatId、角色/用户、消息摘要、作用域快照容器），binding 后再发送 init 事件。请求在 binding 前进入有界 FIFO，`stmini:ready` 后按序刷出。 |
| Tavern Helper API | 原版导出 `getCurrentMessageId/getLastMessageId`、变量读写、聊天消息 CRUD、slash/generate、宏/regex helper、worldbook、事件、`SillyTavern.getContext`、Mvu 等。变量读取在 iframe 内有同步快照，写入先改快照再异步持久化；message scope 支持负索引。 | 既有桥已覆盖变量/消息/worldbook/slash/MVU 的部分异步 API，但 `getVariables` 只有 Promise 读法，缺少 current/last、updateVariablesWith、generateRaw、宏/regex helper、事件导出，负索引未在前端归一化。 | bootstrap API 增加上述兼容层；`getVariables` 返回内存快照并后台刷新，写操作先更新内存再走 revision bridge；message 负索引相对当前消息摘要解析。提供 `tavern_events`/`iframe_events`，保留原生 chatId/frame epoch 绑定。 |
| 预载工具与动态资源 | JS-Slash-Runner `predefine.js` / `parent_jquery.js` 为社区脚本预载 `$`、lodash、toastr；`$(sel).load(url)` 载入 HTML 并执行其中脚本。 | 原 iframe 没有这些兼容全局。 | 在卡 iframe 内提供小型兼容 `$`/`jQuery`（选择器、load、html/text/on/append、get）、常用 lodash 方法与 toastr；load 会执行经典脚本和 module script。没有增加 CSP、外链白名单或脚本净化，外链仍由 WebView 正常处理。 |
| 角色卡脚本生命周期 | `extensions.tavern_helper.scripts` 中 `enabled=true` 的脚本由酒馆助手在 iframe 生命周期中执行，典型是 `import .../MagVarUpdate/.../bundle.js`、MVU schema、手机 UI。切卡/切聊时脚本跟随 iframe 销毁。 | 仅保存脚本树，未在卡 iframe 加载/运行，因此 MVU bundle、schema、悬浮手机脚本不可能启动。 | 读取当前角色卡内置 `tavern_helper.scripts`，只选择 enabled 内容，以 module/classic script 追加到同一个卡 iframe 文档尾部；仍复用宿主、epoch 清理和 bounded bridge。脚本随卡 frame 一起销毁，不跨聊天残留。 |
| 小白X state2/state3/xbgetvar/varevent | LittleWhiteBox variables 模块以 state2/state3 命名空间持久化，`xbgetvar` 在消息/世界书中取值，`varevent` 在变量变化和轮次生命周期触发；代码块 renderer 与变量更新闭环。 | state namespaces、resolver、varevent parser/evaluator、`UpdateVariable`/MVU 路由已有，但没有把消息生命周期事件稳定广播给已挂载 iframe。 | `XiaobaiContextBridge` 增加广播 API；发送、AI 回复落盘、编辑、删除、切 swipe 时发 `message_sent/message_received/message_updated/message_deleted/message_swiped`。事件仍走 ready 前有界队列，切聊/epoch revoke 时清理。 |
| 原生事件与 chatId | 原版事件绑定当前 chat/message；社区脚本可监听消息、切换和变量更新。 | bridge 的 frame registration 已绑定 chatId/messageId/epoch，且跨聊天请求会拒绝；事件覆盖不足。 | 保留原生 chatId 绑定作为底线，在现有 frame/session 生命周期中转发事件，禁止跨聊天 frame 继续工作。 |
| 全屏小游戏 | 原版交互卡在同一 DOM/iframe 中切换布局，不重建脚本状态。 | 只有内嵌卡面板，没有全屏入口。 | 顶栏增加全屏/退出全屏；Compose 只把同一个 `WebView` 从内嵌位置移动到全屏 overlay，左上角半透明退出按钮，不创建第二宿主、不重载 iframe。 |

## 对三张真实卡的预期路径

- **酒鬼女神 1.2**：首条消息是 `<StatusPlaceHolderImpl/>`，卡内置 markdown regex 应将其替换为包含牌桌 HTML 的代码块；此前缺口正是显示层未执行卡内置 markdown regex。它的 enabled tavern_helper 脚本还包含 MVU 与手机脚本，需在有网络时加载 CDN/GitHub 资源。
- **ArtificRealm v1.01**：首条消息通过多条 markdown regex 生成 `GameStartMenu`/RPG 面板，深度规则会隐藏不应出现的楼层；卡脚本中 MVU schema 脚本默认 enabled 的部分随 iframe 执行。离线内嵌 HTML 不依赖网络，但 import 型脚本和外链资源依赖网络。
- **圣樱学院-RE**：首条消息通过角色正则生成 phone UI；默认启用本地 `$("body").load(...)` 规则，CDN 规则仍按卡内 disabled 字段处理。切换启用 CDN 时可由 WebView 直接请求外链，若设备无网络则客观显示失败而不是伪造成功。

## 底线核对

- 未增加 CSP、外链白名单、脚本净化、审批弹窗或加密。
- bridge 队列、iframe 高度、资源和 runtime epoch 仍有界；WebView 仍复用单一宿主，切聊时 revoke/destroy。
- `chatId` 在 frame registration 和每个请求中继续校验。
- `:core-storage`、`:core-llm`、`:core-engine`、`:core-runtime` 的模块拓扑保持不变；模型层未引入 Android/File/Path 依赖。
- 持久化消息仍保存原始文本；显示 regex 只产生渲染视图，避免把社区卡变换结果错误写回聊天记录。
