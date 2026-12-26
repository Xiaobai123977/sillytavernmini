package com.stmini.app.parity

import com.stmini.app.di.StminiAppContainer
import com.stmini.app.feature.chat.STREAMING_HTML_PENDING_LABEL
import com.stmini.app.feature.chat.StreamingPendingKind
import com.stmini.app.feature.chat.containsCommunityHtmlCard
import com.stmini.app.feature.chat.extractHtmlCardBlocks
import com.stmini.app.feature.chat.extractStreamingRenderState
import com.stmini.app.webview.FloorWindowPolicy
import com.stmini.app.webview.SESSION_FLOATING_FLOOR_ID
import com.stmini.app.webview.SessionFloatingHostPolicy
import com.stmini.app.webview.SmartThemeCssTokens
import com.stmini.app.webview.StreamingHtmlUpdateGate
import com.stmini.app.webview.WebViewBootstrapBuilder
import com.stmini.app.webview.WebViewMultiFloorPool
import com.stmini.app.webview.WebViewRenderRequest
import com.stmini.app.webview.WebViewRequestInterceptor
import com.stmini.app.webview.WebViewThirdPartyPreloads
import com.stmini.app.webview.effectiveMultiFloorRenderDepth
import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.model.AiRoutingConfig
import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.BridgeRequestEnvelope
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.ChatId
import com.stmini.core.model.ChatMessage
import com.stmini.core.model.ChatSessionSnapshot
import com.stmini.core.model.ChatSessionSummary
import com.stmini.core.model.CharacterDetail
import com.stmini.core.model.ConnectivityDiagnosticReport
import com.stmini.core.model.DomainResult
import com.stmini.core.model.GenerationPlan
import com.stmini.core.model.LlmClient
import com.stmini.core.model.LlmRequest
import com.stmini.core.model.LlmStreamEvent
import com.stmini.core.model.MessageId
import com.stmini.core.model.ModelConfigResolver
import com.stmini.core.model.OpenAiWireMode
import com.stmini.core.model.PlanResolveRequest
import com.stmini.core.model.PlanStatus
import com.stmini.core.model.PoolEntryId
import com.stmini.core.model.ProviderId
import com.stmini.core.model.ProviderKind
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.RemoteModelInfo
import com.stmini.core.model.ResolvedExecutionTarget
import com.stmini.core.model.SamplingConfig
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.SecretMaterial
import com.stmini.core.model.VariableScopeKind
import com.stmini.core.model.CapabilityLevel
import com.stmini.core.runtime.CapabilityManifestDetector
import com.stmini.core.runtime.tavernhelper.MvuService
import com.stmini.core.runtime.tavernhelper.ScriptTreeRepository
import com.stmini.core.runtime.tavernhelper.TavernVariableScope
import com.stmini.core.runtime.xiaobaix.VareventEngine
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge
import com.stmini.core.runtime.xiaobaix.XiaobaiStateService
import com.stmini.core.runtime.xiaobaix.XiaobaiVarResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Batch 6 P0-10: real community extreme card end-to-end parsing + rendering acceptance matrix.
 * Covers all 7 archetypes: EJS prompt template, CCv3 @@ decorators + embedded assets,
 * inline HTML/details streaming, multi-floor status bar, floating persistent phone scripts,
 * MVU + Zod JSON schema, and XiaobaiX worldbook/varevent/state namespaces.
 * All fixtures live under app/src/test/resources/test_cards (self-contained).
 */
class Batch6CommunityExtremeCardMatrixTest {

    @Test
    fun archetype1EjsPromptTemplateCardParsesAssemblesAndRendersEndToEnd() = withContainer("batch6-ejs") { container, _ ->
        val character = importCard(container, "ejs_prompt_template_card.json")
        assertEquals("星辉学园·EJS模板", character.summary.name)
        assertEquals(CardSpecVersion.V3, character.summary.specVersion)
        val bookEntries = character.rawDocument.root.jsonObject.getValue("data").jsonObject
            .getValue("character_book").jsonObject.getValue("entries").jsonArray
        assertEquals(3, bookEntries.size)

        val session = ok(container.chatFacade.createSession(character.summary.id))
        val chatId = session.summary.id
        val greeting = session.messages.single()
        assertTrue(greeting.text.contains("getvar"), "fixture greeting should contain EJS: " + greeting.text)

        val rendered = ok(container.chatFacade.renderMessagesForDisplay(chatId))
        val shown = rendered.getValue(greeting.id)
        assertTrue(shown.contains("【状态栏】地点：学院广场｜好感度：20／100"), "rendered greeting was: " + shown)
        val persisted = ok(container.chatRepository.get(chatId))
        assertTrue(persisted.messages.single().text.contains("getvar"), "persisted greeting must keep raw EJS text")

        val preview = ok(container.chatFacade.previewPrompt(chatId, draftInput = "隐藏设定"))
        val nl = System.lineSeparator()
        val systemText = preview.systemMessages.joinToString(nl) { it.content }
        val conversationText = preview.conversationMessages.joinToString(nl) { it.content }
        assertTrue(systemText.contains("[EJS注入] 好感度=20 地点=学院广场"), "system prompt missing @INJECT EJS content: " + systemText)
        assertTrue(systemText.contains("触发设定：好感度=21 星象=true"), "system prompt missing evaluated WI entry: " + systemText)
        val allPromptText = systemText + nl + conversationText
        assertFalse(allPromptText.contains("<%"), "raw EJS tags leaked into prompt: " + allPromptText)
    }

    @Test
    fun archetype2Ccv3DecoratorsAndEmbeddedAssetsRouteEndToEnd() = withContainer("batch6-ccv3") { container, dir ->
        val character = importCard(container, "ccv3_decorator_assets_card.json")
        assertEquals("CCv3 装饰器与内嵌资源卡", character.summary.name)
        assertEquals(CardSpecVersion.V3, character.summary.specVersion)
        val session = ok(container.chatFacade.createSession(character.summary.id))
        val preview = ok(container.chatFacade.previewPrompt(session.summary.id, draftInput = "触发词"))
        val systemText = preview.systemMessages.joinToString(System.lineSeparator()) { it.content }
        assertTrue(systemText.contains("ALWAYS_DECORATED"), "always decorator entry missing: " + systemText)
        assertTrue(systemText.contains("FALLBACK_ACTIVE_BODY"), "fallback decorator entry missing: " + systemText)
        assertFalse(systemText.contains("@@"), "CCv3 decorators must be stripped from prompt content: " + systemText)
        val depthBody = preview.conversationMessages.firstOrNull { it.role == "assistant" && it.content == "DEPTH_ASSISTANT_BODY" }
        assertNotNull(depthBody, "depth/role decorator entry missing: " + preview.conversationMessages.map { it.role + ":" + it.content })
        val depthIndex = preview.conversationMessages.indexOfFirst { it.content == "DEPTH_ASSISTANT_BODY" }
        assertTrue(depthIndex >= 0, "depth injection index not found")

        val css = ".hero{color:#58a6ff;background:#0d1117}".toByteArray()
        val sprite = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10, 7, 7, 7)
        val pngCardJson = resourceBytes("ccv3_asset_png_card.json").toString(Charsets.UTF_8)
        val pngBytes = png(
            chunk("tEXt", base64Text("ccv3", pngCardJson.toByteArray(Charsets.UTF_8))),
            chunk("tEXt", base64Text("chara-ext-asset_:styles/card.css", css)),
            chunk("iTXt", itxt("chara-ext-asset_sprites/joy.png", sprite, compressed = true)),
        )
        val pngCharacter = importCardBytes(container, pngBytes, "ccv3_asset.png")
        assertEquals(CardSpecVersion.V3, pngCharacter.summary.specVersion)

        val resolver = container.webViewLocalAssetResolver
        resolver.updateActiveContext(pngCharacter.summary.id, null)
        val cssPayload = resolver.resolve("/assets/styles/card.css")
        assertNotNull(cssPayload, "PNG chara-ext-asset CSS route must resolve")
        assertArrayEquals(css, cssPayload!!.bytes)
        assertEquals("text/css", cssPayload.mimeType)
        val spritePayload = resolver.resolve("/card-assets/" + pngCharacter.summary.id.value + "/sprites/joy.png")
        assertNotNull(spritePayload, "PNG chara-ext-asset iTXt sprite route must resolve")
        assertArrayEquals(sprite, spritePayload!!.bytes)
        assertEquals("image/png", spritePayload.mimeType)

        val interceptor = WebViewRequestInterceptor(localAssetResolver = resolver)
        val assetResponse = interceptor.intercept("https://appassets.androidplatform.net/assets/styles/card.css").resource
        assertNotNull(assetResponse)
        assertEquals(200, assetResponse!!.statusCode)
        assertEquals("text/css", assetResponse.mimeType)
        assertArrayEquals(css, assetResponse.body)
        val traversal = interceptor.intercept("https://appassets.androidplatform.net/assets/../escape.css").resource
        assertNotNull(traversal)
        assertEquals(404, traversal!!.statusCode)
        assertTrue(traversal.body.isEmpty())

        val charxCardJson = resourceBytes("ccv3_decorator_assets_card.json")
        val icon = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val background = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 5, 6, 7, 8)
        val charxBytes = zip(
            "card.json" to charxCardJson,
            "assets/icon/main.png" to icon,
            "assets/sprite/joy.png" to sprite,
            "assets/background/forest.png" to background,
        )
        val charxCharacter = importCardBytes(container, charxBytes, "decorator_assets.charx")
        resolver.updateActiveContext(charxCharacter.summary.id, null)
        val charxSprite = resolver.resolve("/assets/sprite/joy.png")
        assertNotNull(charxSprite, "CharX embedded sprite route must resolve")
        assertArrayEquals(sprite, charxSprite!!.bytes)
        val charxIcon = resolver.resolve("/assets/icon/main.png")
        assertNotNull(charxIcon, "CharX embedded icon route must resolve")
        assertArrayEquals(icon, charxIcon!!.bytes)
        val charxBackground = resolver.resolve("/card-assets/" + charxCharacter.summary.id.value + "/background/forest.png")
        assertNotNull(charxBackground, "CharX embedded background route must resolve")
        assertArrayEquals(background, charxBackground!!.bytes)

        val html = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:ccv3",
            documentId = "doc-ccv3",
            html = """<div class="ccv3-card">assets</div>""",
            initContext = buildJsonObject { put("chatId", session.summary.id.value); put("characterId", character.summary.id.value) },
            themeTokens = SmartThemeCssTokens.dark(),
        )
        assertNodeHtmlSyntax(dir, "ccv3-card", html)
    }

    @Test
    fun archetype3InlineHtmlDetailsStyleAndStreamingBeautification() = withContainer("batch6-inline") { container, dir ->
        val worldCard = importCard(container, "world_simulator_render_card.json")
        assertEquals("世界模拟器·修改器(渲染版)", worldCard.summary.name)
        assertTrue(worldCard.firstMessage.length > 9000)
        assertTrue(containsCommunityHtmlCard(worldCard.firstMessage))
        val worldExtracted = extractHtmlCardBlocks(worldCard.firstMessage)
        assertTrue(worldExtracted.htmlBlocks.isNotEmpty(), "world simulator card must expose HTML blocks")
        val worldHtml = worldExtracted.htmlBlocks.joinToString(System.lineSeparator())
        assertTrue(worldHtml.contains("<style"), "world simulator HTML should contain inline style block")
        assertTrue(worldExtracted.visibleMarkdown.contains("世界引擎"), "prose before HTML fence must stay visible")
        assertFalse(WebViewBootstrapBuilder.isPureStreamingFragment(worldHtml), "script-bearing card HTML must defer to full card load")

        val inlineCard = importCard(container, "inline_html_details_card.json")
        val session = ok(container.chatFacade.createSession(inlineCard.summary.id))
        val rendered = ok(container.chatFacade.renderMessagesForDisplay(session.summary.id)).values.single()
        assertTrue(rendered.contains("<details><summary>角色档案</summary>"), rendered)
        val extracted = extractHtmlCardBlocks(rendered)
        val joinedHtml = extracted.htmlBlocks.joinToString(System.lineSeparator())
        assertTrue(joinedHtml.contains("status-card"), "rich html style/div block missing: " + joinedHtml)
        assertTrue(joinedHtml.contains("inline-widget"), "fenced html widget missing: " + joinedHtml)
        assertTrue(joinedHtml.contains("window.__WIDGET__=true"), "script in html fence missing: " + joinedHtml)
        val allText = extracted.visibleMarkdown + System.lineSeparator() + joinedHtml
        assertTrue(allText.contains("深层档案") && allText.contains("嵌套内容"), "nested details content must be retained")
        assertTrue(extracted.visibleMarkdown.contains("开场白") && extracted.visibleMarkdown.contains("结尾段落"), "prose segments must remain: " + extracted.visibleMarkdown)
        assertFalse(extracted.visibleMarkdown.contains("<style>.status-card"), "style rich block must move out of markdown prose")

        val fence = String(charArrayOf(96.toChar(), 96.toChar(), 96.toChar()))
        val partial = "草稿正文" + System.lineSeparator() + fence + "html" + System.lineSeparator() + """<div class="streaming-card"><span>生成中"""
        val streaming = extractStreamingRenderState(partial)
        assertTrue(streaming.hasPendingHtml, "unclosed html fence must expose a streaming placeholder")
        assertEquals(StreamingPendingKind.HTML_FENCE, streaming.pendingKind)
        assertEquals(STREAMING_HTML_PENDING_LABEL, streaming.pendingLabel)
        assertTrue(streaming.visibleMarkdown.contains("草稿正文"))
        val complete = extractStreamingRenderState("草稿正文" + System.lineSeparator() + fence + "html" + System.lineSeparator() + """<div class="streaming-card"><span>完成</span></div>""" + System.lineSeparator() + fence)
        assertFalse(complete.hasPendingHtml)
        assertTrue(complete.htmlBlocks.joinToString(System.lineSeparator()).contains("streaming-card"))

        var now = 1000L
        val gate = StreamingHtmlUpdateGate(minIntervalMs = 300L, nowMs = { now })
        assertTrue(gate.shouldApply("<div>1</div>"))
        assertFalse(gate.shouldApply("<div>1</div>"))
        assertFalse(gate.shouldApply("<div>2</div>"))
        now = 1300L
        assertTrue(gate.shouldApply("<div>2</div>"))
        now = 1400L
        assertFalse(gate.shouldApply("<div>2</div>"))

        val lightTokens = SmartThemeCssTokens.light(fontSizeSp = 17f)
        val html = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:inline",
            documentId = "doc-inline",
            html = rendered,
            initContext = buildJsonObject { put("chatId", session.summary.id.value); put("currentMessageId", 0); put("lastMessageId", 0) },
            themeTokens = lightTokens,
        )
        assertTrue(html.contains("--SmartThemeBodyColor"))
        assertTrue(html.contains("--SmartThemeFontSize: 17px"))
        assertTrue(html.contains("stmini:stream-html"))
        assertTrue(html.contains("__STMINI_STREAM_UPDATE__"))
        assertTrue(html.contains("globalObj.YAML = YAML"))
        assertTrue(html.contains("globalObj.z = z"))
        assertTrue(html.contains("window.__STMINI_INIT__ = JSON.parse"))
        assertTrue(html.contains("window.__WIDGET__=true"))
        assertNodeHtmlSyntax(dir, "inline-card", html)
    }

    @Test
    fun archetype4MultiFloorStatusBarRegexDepthAndPoolConcurrency() = withContainer("batch6-multifloor") { container, dir ->
        val character = importCard(container, "status_bar_multifloor_card.json")
        assertEquals("多楼层状态栏卡", character.summary.name)
        val chatId = ChatId("status-chat")
        val placeholder = "<StatusPlaceHolderImpl/>"
        val messages = listOf(
            ChatMessage.of(MessageId("m0"), "assistant", character.summary.name, character.summary.id, placeholder, listOf(placeholder), 0, false, 1L, RawJsonDocument.empty()),
            ChatMessage.of(MessageId("m1"), "user", "You", null, "看牌桌", listOf("看牌桌"), 0, false, 2L, RawJsonDocument.empty()),
            ChatMessage.of(MessageId("m2"), "assistant", character.summary.name, character.summary.id, placeholder, listOf(placeholder), 0, false, 3L, RawJsonDocument.empty()),
        )
        val snapshot = ChatSessionSnapshot.of(
            ChatSessionSummary(chatId, character.summary.id, null, "状态栏楼层", messages.size, 0L, 10L),
            messages,
            null,
            emptyList(),
        )
        ok(container.chatRepository.save(snapshot, null, true))
        ok(container.chatFacade.openSession(chatId))

        val rendered = ok(container.chatFacade.renderMessagesForDisplay(chatId))
        val latest = rendered.getValue(MessageId("m2"))
        assertTrue(latest.contains("STATUS_LATEST"), "latest floor placeholder must be replaced by status bar HTML: " + latest)
        assertTrue(extractHtmlCardBlocks(latest).htmlBlocks.joinToString(System.lineSeparator()).contains("STATUS_LATEST"))
        val older = rendered.getValue(MessageId("m0"))
        assertTrue(older.contains("[历史楼层状态栏]"), "older floor should use minDepth regex replacement: " + older)
        assertFalse(older.contains("STATUS_LATEST"), "older floor must not use maxDepth=0 latest regex")
        assertFalse(older.contains("<StatusPlaceHolderImpl/>"), "older placeholder must be replaced by depth>=1 rule")
        assertEquals("看牌桌", rendered.getValue(MessageId("m1")))
        val persisted = ok(container.chatRepository.get(chatId))
        assertEquals(placeholder, persisted.messages.first().text)
        assertEquals(placeholder, persisted.messages.last().text)

        val pool = WebViewMultiFloorPool(renderDepth = 3)
        assertEquals(3, effectiveMultiFloorRenderDepth(0))
        val floors = listOf("message_m0", "message_m1", "message_m2", "message_m3", "message_m4")
        val delta = pool.syncCandidates(floors)
        assertEquals(floors.takeLast(3), pool.activeFloorIds())
        assertEquals(floors.take(2), pool.placeholderFloorIds())
        assertEquals(floors.takeLast(3), delta.activated)
        val window = FloorWindowPolicy.forRenderDepth(3)
        floors.forEach { window.put(it, "h-" + it) }
        assertEquals(3, window.floors().count { it.active })
        assertFalse(window.floors().first { it.id == "message_m0" }.active)
        val expanded = pool.expand("message_m0")
        assertEquals(setOf("message_m0", "message_m3", "message_m4"), pool.activeFloorIds().toSet())
        assertTrue(expanded.deactivated.isNotEmpty())
        pool.collapse("message_m0")
        assertFalse(pool.isActive("message_m0"))
        val deepPool = WebViewMultiFloorPool(renderDepth = 99)
        assertEquals(8, deepPool.effectiveRenderDepth)
        val deepFloors = (1..12).map { "floor-" + it }
        deepPool.syncCandidates(deepFloors)
        assertEquals(deepFloors.takeLast(8), deepPool.activeFloorIds())
        assertEquals(4, deepPool.placeholderFloorIds().size)

        val extractedHtml = extractHtmlCardBlocks(latest).htmlBlocks.joinToString(System.lineSeparator())
        val request = WebViewRenderRequest(
            floorId = "message_m2",
            html = extractedHtml,
            summary = character.summary.name,
            chatId = chatId,
            messageId = MessageId("m2"),
            swipeIndex = 0,
            scripts = emptyList(),
            initContext = buildJsonObject { put("chatId", chatId.value); put("currentMessageId", 2) },
            themeTokens = SmartThemeCssTokens.Default,
        )
        val floorHtml = WebViewBootstrapBuilder.cardHtml(
            frameId = request.floorId,
            documentId = "doc-m2",
            html = request.html,
            scripts = request.scripts,
            initContext = request.initContext,
            themeTokens = request.themeTokens,
        )
        assertTrue(floorHtml.contains("STATUS_LATEST"))
        assertTrue(floorHtml.contains("window.__STATUS_LATEST__=true"))
        assertNodeHtmlSyntax(dir, "multifloor-m2", floorHtml)
    }

    @Test
    fun archetype5FloatingPhonePersistentScriptsButtonsAndBridge() = withContainer("batch6-floating") { container, dir ->
        val character = importCard(container, "floating_phone_card.json")
        assertEquals("悬浮手机常驻脚本卡", character.summary.name)
        val snapshot = container.scriptTreeRepository.readCard(character.rawDocument)
        assertEquals(3, snapshot.trees.size)
        val active = ok(container.scriptTreeRepository.resolveActiveScripts(
            characterId = character.summary.id.value,
            embeddedCharacterTrees = snapshot.trees,
        ))
        assertEquals(listOf("手机 UI 常驻模块", "MVU 模块脚本"), active.map { it.name })
        val contents = active.map { it.content }.filter { it.isNotBlank() }
        assertEquals(2, contents.size)
        assertTrue(contents.any { it.contains("window.__PHONE__") })
        assertTrue(contents.any { it.startsWith("import 'https://cdn.jsdelivr.net/gh/MagicalAstrogy/MagVarUpdate") })
        val buttons = ScriptTreeRepository.visibleButtonsFromActive(active)
        assertEquals(1, buttons.size)
        assertEquals("打开手机", buttons.single().name)
        assertEquals("phone-main", buttons.single().scriptId)
        assertFalse(buttons.any { it.name == "隐藏面板" })
        assertTrue(buttons.single().eventName.startsWith("phone-main_"))

        assertTrue(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = true))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false, renderersActive = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false, tavernHelperEnabled = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = false, hasFloorHtml = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false, hasChat = false))
        assertEquals("__stmini_session_floating__", SESSION_FLOATING_FLOOR_ID)
        assertEquals(SESSION_FLOATING_FLOOR_ID, SessionFloatingHostPolicy.FLOATING_FLOOR_ID)

        val floatingHtml = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:floating",
            documentId = "doc-floating",
            html = """<div id="stmini-session-floating-root"></div>""",
            scripts = contents,
            initContext = buildJsonObject {
                put("chatId", "floating-chat")
                put("currentMessageId", 2)
                put("lastMessageId", 2)
                put("characterName", "悬浮手机常驻脚本")
                put("userName", "You")
            },
            themeTokens = SmartThemeCssTokens.dark(),
        )
        assertTrue(floatingHtml.contains("window.__PHONE__"))
        assertTrue(floatingHtml.contains("type=" + '"' + "module"))
        assertTrue(floatingHtml.contains("window.__MODULE__ = true"))
        assertFalse(floatingHtml.contains("window.__DISABLED__"))
        val initIdx = floatingHtml.indexOf("window.__STMINI_INIT__ = JSON.parse")
        val bodyIdx = floatingHtml.indexOf("stmini-session-floating-root")
        val scriptIdx = floatingHtml.indexOf("window.__PHONE__")
        assertTrue(initIdx >= 0 && bodyIdx > initIdx && scriptIdx > bodyIdx)
        assertNodeHtmlSyntax(dir, "floating-card", floatingHtml)

        val community = importCard(container, "tavern_helper_script_card.json")
        val communityTrees = container.scriptTreeRepository.readCard(community.rawDocument).trees
        assertEquals(1, communityTrees.size)
        val communityActive = ok(container.scriptTreeRepository.resolveActiveScripts(
            characterId = community.summary.id.value,
            embeddedCharacterTrees = communityTrees,
        ))
        assertTrue(communityActive.single().content.contains("tavern_events.MESSAGE_RECEIVED"))
        assertTrue(ScriptTreeRepository.visibleButtonsFromActive(communityActive).isEmpty())
    }

    @Test
    fun archetype6MvuZodSchemaPreloadsPersistenceAndSwipeVariableSync() = withContainer("batch6-mvu") { container, dir ->
        val mvuCard = resourceJson("mvu_sample_card.json")
        val mvuCharacter = importCard(container, "mvu_sample_card.json")
        assertEquals("示例-MVU", mvuCharacter.summary.name)
        val regexScripts = mvuCharacter.rawDocument.root.jsonObject.getValue("data").jsonObject
            .getValue("extensions").jsonObject.getValue("regex_scripts").jsonArray
        assertEquals(2, regexScripts.size)

        val updateMessage = "叙事正文。" + System.lineSeparator() + """<UpdateVariable>
<JSONPatch>
[{"op":"replace","path":"/角色/心情","value":"放松"}]
</JSONPatch>
</UpdateVariable>"""
        val chatId = ChatId("mvu-chat")
        val message = ChatMessage.of(MessageId("m1"), "assistant", mvuCharacter.summary.name, mvuCharacter.summary.id, updateMessage, listOf(updateMessage), 0, false, 100L, RawJsonDocument.empty())
        ok(container.chatRepository.save(
            ChatSessionSnapshot.of(ChatSessionSummary(chatId, mvuCharacter.summary.id, null, "MVU Chat", 1, 0L, 100L), listOf(message), null, emptyList()),
            null,
            true,
        ))
        ok(container.chatFacade.openSession(chatId))
        val rendered = ok(container.chatFacade.renderMessagesForDisplay(chatId)).getValue(MessageId("m1"))
        assertTrue(rendered.contains("叙事正文。"), rendered)
        assertFalse(rendered.contains("<UpdateVariable>"), rendered)
        assertFalse(rendered.contains("JSONPatch"), rendered)
        val preview = ok(container.chatFacade.previewPrompt(chatId))
        val historyText = preview.conversationMessages.joinToString(System.lineSeparator()) { it.content }
        assertFalse(historyText.contains("<UpdateVariable>"), "promptOnly regex must hide UpdateVariable in prompt history: " + historyText)
        assertTrue(historyText.contains("叙事正文。"))
        assertEquals(updateMessage, ok(container.chatRepository.get(chatId)).messages.single().text)

        val initEntry = mvuCard.getValue("data").jsonObject.getValue("character_book").jsonObject
            .getValue("entries").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
        val applied = ok(MvuService.applyToData(RawJsonDocument.fromJsonString(initEntry), "_.set('角色.心情', '紧张'); _.add('角色.信任', 5)"))
        val appliedRoot = applied.variables.root.jsonObject
        assertEquals("紧张", appliedRoot.getValue("角色").jsonObject.getValue("心情").jsonPrimitive.content)
        assertEquals("5", appliedRoot.getValue("角色").jsonObject.getValue("信任").jsonPrimitive.content)

        val nestedCard = resourceJson("mvu_nested_status_card.json")
        val nestedInitContent = nestedCard.getValue("data").jsonObject.getValue("character_book").jsonObject
            .getValue("entries").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
        val nestedApplied = ok(MvuService.applyToData(
            RawJsonDocument.fromJsonString(nestedInitContent),
            """_.set('inventory[0].name', 'blade'); _.set('stats["a.b"]', 2); _.set('状态["生命.当前"]', 90); _.unset('stats["a.b"]')""",
        ))
        val nestedRoot = nestedApplied.variables.root.jsonObject
        assertEquals("blade", nestedRoot.getValue("inventory").jsonArray.first().jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals("90", nestedRoot.getValue("状态").jsonObject.getValue("生命.当前").jsonPrimitive.content)
        assertFalse(nestedRoot.getValue("stats").jsonObject.containsKey("a.b"))

        val preloadScript = WebViewThirdPartyPreloads.buildAllPreloadsScript()
        assertTrue(preloadScript.contains("globalObj.YAML = YAML"))
        assertTrue(preloadScript.contains("globalObj.z = z"))
        val moduleBody = "import 'https://cdn.jsdelivr.net/gh/MagicalAstrogy/MagVarUpdate@test/bundle.js';" + System.lineSeparator() + "window.__MVU_BUNDLE__ = true;"
        val mvuHtml = WebViewBootstrapBuilder.cardHtml(
            frameId = "runtime:card:mvu",
            documentId = "doc-mvu",
            html = """<div class="mvu-panel">MVU</div>""",
            scripts = listOf(moduleBody),
            initContext = buildJsonObject { put("chatId", chatId.value); put("currentMessageId", 0) },
            themeTokens = SmartThemeCssTokens.dark(),
        )
        assertTrue(mvuHtml.contains("globalObj.YAML = YAML"))
        assertTrue(mvuHtml.contains("globalObj.z = z"))
        assertTrue(mvuHtml.contains("type=" + '"' + "module"))
        assertTrue(mvuHtml.contains("window.__MVU_BUNDLE__ = true"))
        assertNodeHtmlSyntax(dir, "mvu-card", mvuHtml)
        if (nodeAvailable()) {
            val runtimeLines = listOf(
                "const parsed = globalThis.YAML.parse('{hp: 10, name: Ada}');",
                "if (parsed.hp !== 10 || parsed.name !== 'Ada') throw new Error('YAML parse failed');",
                "const schema = globalThis.z.object({ hp: globalThis.z.number().min(0), name: globalThis.z.string() });",
                "if (!schema.safeParse({ hp: 12, name: 'Ada' }).success) throw new Error('Zod valid rejected');",
                "if (schema.safeParse({ hp: -1, name: 'Ada' }).success) throw new Error('Zod invalid accepted');",
                "console.log('STMINI_PRELOAD_OK');",
            )
            val js = preloadScript + System.lineSeparator() + runtimeLines.joinToString(System.lineSeparator()) + System.lineSeparator()
            val out = runNodeScript(dir, "preload-runtime", js)
            assertTrue(out.contains("STMINI_PRELOAD_OK"), "YAML/Zod preload runtime failed: " + out)
        }

        val service = container.tavernVariableService
        val schema = RawJsonDocument.fromJsonString("""{"type":"object","required":["affection"],"properties":{"affection":{"type":"integer","minimum":0,"maximum":100,"default":20},"mood":{"type":"string","default":"平静"}},"additionalProperties":false}""")
        ok(service.registerVariableSchema(TavernVariableScope.Global, schema))
        val invalid = service.replaceVariables(TavernVariableScope.Global, 3, 0, RawJsonDocument.fromJsonString("""{"affection":"high","extra":true}"""), validateSchema = true)
        assertTrue(invalid is DomainResult.Err)
        assertEquals("variable_schema_violation", (invalid as DomainResult.Err).error.code)
        ok(service.replaceVariables(TavernVariableScope.Global, 3, 0, RawJsonDocument.fromJsonString("""{"affection":65}"""), validateSchema = true))
        val saved = ok(service.getVariables(TavernVariableScope.Global, 3)).root.jsonObject
        assertEquals("65", saved.getValue("affection").jsonPrimitive.content)
        assertEquals("平静", saved.getValue("mood").jsonPrimitive.content)

        val reopened = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver())
        try {
            val persistedSchema = ok(reopened.tavernVariableService.getVariableSchema(TavernVariableScope.Global))
            assertNotNull(persistedSchema, "variable schema must persist across app container recreation")
            val reopenedVars = ok(reopened.tavernVariableService.getVariables(TavernVariableScope.Global, 3)).root.jsonObject
            assertEquals("65", reopenedVars.getValue("affection").jsonPrimitive.content)
        } finally {
            runCatching { reopened.close() }
        }

        val swipeChat = ChatId("swipe-chat")
        val swipeMessage = MessageId("swipe-message")
        fun swipeKey(index: Int): ScopeKey = ScopeKey.of(VariableScopeKind.MESSAGE, chatId = swipeChat, messageId = swipeMessage, swipeId = index.toString())
        for (index in 0..2) {
            ok(service.replaceVariables(swipeKey(index), 4, 0, RawJsonDocument.fromJsonObject(buildJsonObject { put("slot", JsonPrimitive(index)) })))
        }
        assertTrue(service.syncSwipeDeletion(swipeChat, swipeMessage, 0, 3, scopeEpoch = 4) is DomainResult.Ok)
        assertEquals("1", ok(service.getVariables(swipeKey(0), 4)).root.jsonObject.getValue("slot").jsonPrimitive.content)
        assertEquals("2", ok(service.getVariables(swipeKey(1), 4)).root.jsonObject.getValue("slot").jsonPrimitive.content)
        assertTrue(ok(service.getVariables(swipeKey(2), 4)).root.jsonObject.isEmpty())
    }

    @Test
    fun archetype7XiaobaiXWorldbookVareventNamespacesAndLifecycleEvents() = withContainer("batch6-xiaobaix") { container, _ ->
        val detector = CapabilityManifestDetector()
        val worldDoc = RawJsonDocument.fromJsonString(resourceBytes("xiaobaix_chicago_world.json").toString(Charsets.UTF_8))
        val worldManifest = detector.detect(worldDoc)
        assertEquals(CapabilityLevel.L3, worldManifest.level)
        assertEquals(setOf("LittleWhiteBox", "varevent"), worldManifest.capabilities)
        val worldEntries = com.stmini.core.engine.worldinfo.WorldInfoParser.parse(worldDoc, "xiaobaix_chicago_world.json")
        assertEquals(25, worldEntries.size)

        val allText = strings(worldDoc.root).joinToString(System.lineSeparator())
        val vareventEngine = VareventEngine()
        val events = vareventEngine.parse(allText)
        assertTrue(events.size >= 10, "real xiaobaix varevents should be parsed: " + events.size)
        assertTrue(events.zipWithNext().all { it.first.order < it.second.order })
        assertTrue(events.any { it.condition?.contains("声望.混乱") == true })
        val eventValues: Map<String, JsonElement> = mapOf(
            "声望.混乱" to JsonPrimitive(100),
            "声望.秩序" to JsonPrimitive(20),
            "可攻略.角色列表" to JsonArray(emptyList()),
        )
        val evaluated = vareventEngine.evaluate(events) { path ->
            eventValues[path] ?: if (path.contains("角色列表")) JsonArray(emptyList()) else JsonPrimitive(20)
        }
        assertTrue(evaluated is DomainResult.Ok<*>)
        val winners = (evaluated as DomainResult.Ok<*>).value as List<VareventEngine.Evaluation>
        assertTrue(winners.isNotEmpty())
        assertTrue(winners.any { it.event.blockIndex == 1 })
        assertTrue(winners.any { it.event.blockIndex == 3 })

        val xbxCharacter = importCard(container, "xbx_l3_external_card.json")
        assertEquals("XBX external", xbxCharacter.summary.name)
        assertEquals(CardSpecVersion.V3, xbxCharacter.summary.specVersion)
        val xbxManifest = detector.detect(xbxCharacter.rawDocument)
        assertEquals(CapabilityLevel.L3, xbxManifest.level)
        assertTrue(xbxManifest.capabilities.containsAll(setOf("LittleWhiteBox", "varevent", "html_script", "external_https_resources")))
        assertTrue(xbxCharacter.description.contains("https://cdn.example.test/card.css"))
        assertTrue(xbxCharacter.personality.contains("{{xbgetvar::状态.生命}}"))
        assertFalse(extractHtmlCardBlocks(xbxCharacter.description).htmlBlocks.isEmpty())

        val stateScope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("xbx-state-chat"))
        val seed = RawJsonDocument.fromJsonString("""{"opaque":{"keep":true},"LittleWhiteBox_state2":{"v":2},"lwb-state3":{"v":3}}""")
        ok(container.scopedVariableRepository.write(stateScope, 4, 0, seed))
        ok(container.xiaobaiStateService.writeState(stateScope, 4, XiaobaiStateService.STATE2_NAMESPACE, JsonObject(mapOf("v" to JsonPrimitive(20))), 1))
        val rereadRoot = ok(container.scopedVariableRepository.read(stateScope, 4)).data.root.jsonObject
        assertEquals("3", rereadRoot.getValue("lwb-state3").jsonObject.getValue("v").jsonPrimitive.content)
        assertEquals("true", rereadRoot.getValue("opaque").jsonObject.getValue("keep").jsonPrimitive.content)
        val state2 = ok(container.xiaobaiStateService.readState(stateScope, 4, XiaobaiStateService.STATE2_NAMESPACE))
        assertEquals("20", state2.value!!.jsonObject.getValue("v").jsonPrimitive.content)
        val state3 = ok(container.xiaobaiStateService.readState(stateScope, 4, XiaobaiStateService.STATE3_NAMESPACE))
        assertEquals("3", state3.value!!.jsonObject.getValue("v").jsonPrimitive.content)

        val yamlState = XiaobaiVarResolver.parseYaml("""状态栏:
  声望:
    秩序: 25
  roster:
    - 名字: Ada
      统计: [ignored]""")
        val varScope = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("xbx-var-chat"))
        ok(container.scopedVariableRepository.write(varScope, 1, 0, RawJsonDocument.of(checkNotNull(yamlState))))
        val resolver = container.xiaobaiVarResolver
        assertEquals("25", ok(resolver.xbgetvar(varScope, 1, "状态栏.声望.秩序")))
        assertEquals("Ada", ok(resolver.xbgetvar(varScope, 1, "状态栏.roster[0].名字")))
        val yamlOut = ok(resolver.xbgetvarYaml(varScope, 1, "状态栏.roster"))
        assertTrue(yamlOut.contains("名字: Ada"), yamlOut)
        val indexed = ok(resolver.xbgetvarYaml(varScope, 1, "状态栏.roster", true))
        assertTrue(indexed.contains("# [0]"), indexed)
        val expanded = ok(resolver.replaceMacros(varScope, 1, "order={{xbgetvar::状态栏.声望.秩序}} yaml={{xbgetvar_yaml::状态栏.roster}} idx={{xbgetvar_yaml_idx::状态栏.roster}}"))
        assertTrue(expanded.contains("order=25"))
        assertTrue(expanded.contains("名字: Ada"))
        assertTrue(expanded.contains("# [0]"))

        val delivered = mutableListOf<String>()
        val bridge = XiaobaiContextBridge(maxPendingPerFrame = 8) { _, event -> delivered += event.name }
        bridge.registerFrame("xbx-frame", 10, chatId = ChatId("xbx-chat"))
        listOf("message_sent", "message_received", "message_swiped", "chat_changed").forEach { name ->
            assertTrue(bridge.publish("xbx-frame", 10, name))
        }
        assertEquals(4, bridge.pendingCount("xbx-frame", 10))
        assertEquals(4, bridge.markReady("xbx-frame", 10))
        assertEquals(listOf("message_sent", "message_received", "message_swiped", "chat_changed"), delivered)
        assertEquals(0, bridge.revokeEpoch(10))
        assertEquals(0, bridge.pendingCount("xbx-frame", 10))
        bridge.registerFrame("xbx-frame", 12, chatId = ChatId("xbx-chat"))
        assertTrue(bridge.publish("xbx-frame", 12, "message_updated"))
        assertEquals(1, bridge.revokeEpoch(12))
        assertEquals(0, bridge.pendingCount("xbx-frame", 12))
        bridge.registerFrame("xbx-frame", 11, chatId = ChatId("xbx-chat"))
        assertTrue(bridge.publish("xbx-frame", 11, "chat_deleted"))
        assertEquals(1, bridge.unregisterFrame("xbx-frame"))

        val auth = BridgeAuthContext.of("proxy", "runtime", "frame", "token", "https://appassets.androidplatform.net")
        val denied = container.xiaobaiXRouter.route(
            auth,
            BridgeRequestEnvelope.of("req-os", "frame", "xiaobai.os", 4, 0, RawJsonDocument.empty(), runtimeId = "runtime"),
        )
        assertEquals(BridgeResponseStatus.DENIED, denied.status)
        assertEquals("capability_unsupported", denied.errorCode)
    }

    @Test
    fun stscriptInjectListFlushAndFilterThroughActiveCommunityChat() = withContainer("batch6-stscript") { container, _ ->
        StscriptPromptInjectionStore.shared.clearAll()
        try {
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id
            assertEquals("temp", stscript(container, "/inject id=temp position=chat depth=1 role=assistant ephemeral=true scan=true hidden words"))
            val list = Json.parseToJsonElement(stscript(container, "/listinjects")).jsonObject
            val entry = list.getValue("temp").jsonObject
            assertEquals("hidden words", entry.getValue("value").jsonPrimitive.content)
            assertEquals("chat", entry.getValue("position").jsonPrimitive.content)
            assertEquals("assistant", entry.getValue("role").jsonPrimitive.content)
            assertEquals(true, entry.getValue("scan").jsonPrimitive.booleanOrNull)
            assertEquals(true, entry.getValue("ephemeral").jsonPrimitive.booleanOrNull)
            assertTrue(stscript(container, "/listinjects return=text").contains("temp: hidden words"))
            val preview = ok(container.chatFacade.previewPrompt(chatId))
            assertTrue(preview.conversationMessages.any { it.role == "assistant" && it.content == "hidden words" }, "injected prompt missing: " + preview.conversationMessages.map { it.role + ":" + it.content })
            assertEquals("fyes", stscript(container, "/inject id=fyes filter={: /pass true :} yes-inject"))
            assertEquals("fno", stscript(container, "/inject id=fno filter={: /pass false :} no-inject"))
            val filteredPreview = ok(container.chatFacade.previewPrompt(chatId))
            val contents = (filteredPreview.systemMessages + filteredPreview.conversationMessages).map { it.content }
            assertTrue(contents.contains("yes-inject"), contents.toString())
            assertFalse(contents.contains("no-inject"), contents.toString())
            assertEquals("", stscript(container, "/flushinject temp"))
            assertFalse(stscript(container, "/listinjects").contains("temp"))
            assertEquals("", stscript(container, "/flushinject"))
            assertEquals("{}", stscript(container, "/listinjects"))
        } finally {
            StscriptPromptInjectionStore.shared.clearAll()
        }
    }

    private fun withContainer(prefix: String, block: suspend (StminiAppContainer, File) -> Unit) {
        val dir = Files.createTempDirectory(prefix).toFile()
        val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver())
        try {
            runBlocking { withTimeout(40_000) { block(container, dir) } }
        } finally {
            runCatching { container.close() }
            dir.deleteRecursively()
        }
    }

    private suspend fun <T> ok(result: DomainResult<T>): T = when (result) {
        is DomainResult.Ok -> result.value
        is DomainResult.Err -> throw AssertionError("Expected Ok but got " + result.error.code + ": " + result.error.message)
    }

    private suspend fun stscript(container: StminiAppContainer, script: String): String =
        ok(container.stscriptExecutor.execute(script)).output.orEmpty()

    private fun resourceBytes(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/test_cards/" + name)) { "Missing test card resource " + name }.use { it.readBytes() }

    private fun resourceJson(name: String): JsonObject =
        Json.parseToJsonElement(resourceBytes(name).toString(Charsets.UTF_8)).jsonObject

    private suspend fun importCard(container: StminiAppContainer, name: String): CharacterDetail =
        importCardBytes(container, resourceBytes(name), name)

    private suspend fun importCardBytes(container: StminiAppContainer, bytes: ByteArray, fileName: String): CharacterDetail {
        val imported = ok(container.characterFacade.importCard(bytes, fileName))
        return imported.character
    }

    private fun strings(element: JsonElement): List<String> = when (element) {
        is JsonPrimitive -> if (element.isString) listOf(element.content) else emptyList()
        is JsonObject -> element.values.flatMap(::strings)
        is JsonArray -> element.flatMap(::strings)
        JsonNull -> emptyList()
    }

    private fun base64Text(keyword: String, value: ByteArray): ByteArray =
        keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + Base64.getEncoder().encode(value)

    private fun itxt(keyword: String, value: ByteArray, compressed: Boolean): ByteArray {
        val encoded = Base64.getEncoder().encode(value)
        val payload = if (compressed) {
            ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(encoded) } }.toByteArray()
        } else {
            encoded
        }
        return keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, if (compressed) 1 else 0, 0, 0, 0) + payload
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
        return ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN).putInt(data.size).put(typeBytes).put(data).putInt(crc).array()
    }

    private fun png(vararg chunks: ByteArray): ByteArray =
        byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + chunks.fold(byteArrayOf()) { acc, next -> acc + next } + chunk("IEND", byteArrayOf())

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { archive ->
            files.forEach { (name, value) ->
                archive.putNextEntry(ZipEntry(name))
                archive.write(value)
                archive.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun nodeAvailable(): Boolean = try {
        val process = ProcessBuilder("node", "--version").redirectErrorStream(true).start()
        process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
    } catch (_: Exception) {
        false
    }

    private fun extractInlineScripts(html: String): List<Pair<Boolean, String>> {
        val scripts = mutableListOf<Pair<Boolean, String>>()
        var index = 0
        while (index < html.length) {
            val start = html.indexOf("<script", index)
            if (start < 0) break
            val openEnd = html.indexOf('>', start)
            if (openEnd < 0) break
            val openTag = html.substring(start, openEnd + 1)
            val closeStart = html.indexOf("</script>", openEnd + 1)
            if (closeStart < 0) break
            val body = html.substring(openEnd + 1, closeStart)
            val module = openTag.contains("type=" + '"' + "module") || openTag.contains("type='" + "module") || body.trimStart().startsWith("import ")
            if (!openTag.contains("src=") && body.isNotBlank()) scripts += (module to body)
            index = closeStart + "</script>".length
        }
        return scripts
    }

    private fun checkNodeSyntax(dir: File, name: String, source: String, module: Boolean) {
        val extension = if (module) ".mjs" else ".js"
        val file = File(dir, name + extension)
        file.writeText(source)
        val process = ProcessBuilder("node", "--check", file.absolutePath).redirectErrorStream(true).start()
        val finished = process.waitFor(15, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!finished) {
            process.destroyForcibly()
            throw AssertionError("node --check timed out for " + name)
        }
        assertEquals(0, process.exitValue(), "node --check failed for " + name + ": " + output)
    }

    private fun assertNodeHtmlSyntax(dir: File, name: String, html: String) {
        if (!nodeAvailable()) return
        val scripts = extractInlineScripts(html)
        assertTrue(scripts.isNotEmpty(), "cardHtml must contain inline bootstrap scripts for " + name)
        scripts.forEachIndexed { index, pair ->
            val module = pair.first
            val script = pair.second
            checkNodeSyntax(dir, name + "-script-" + index, script, module)
        }
    }

    private fun runNodeScript(dir: File, name: String, source: String): String {
        val file = File(dir, name + ".cjs")
        file.writeText(source)
        val process = ProcessBuilder("node", file.absolutePath).redirectErrorStream(true).start()
        val finished = process.waitFor(20, TimeUnit.SECONDS)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!finished) {
            process.destroyForcibly()
            throw AssertionError("node script timed out for " + name)
        }
        assertEquals(0, process.exitValue(), "node script failed for " + name + ": " + output)
        return output
    }

    private class ReadyResolver : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
            GenerationPlan.of(
                PlanStatus.READY,
                listOf(
                    ResolvedExecutionTarget.of(
                        PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE,
                        "https://example.test", OpenAiWireMode.CHAT_COMPLETIONS, "gpt-4o", emptyMap(), emptySet(),
                        SecretMaterial.of("secret"), SamplingConfig.of(),
                    ),
                ),
                AiRoutingConfig(),
            ),
        )
    }
}
