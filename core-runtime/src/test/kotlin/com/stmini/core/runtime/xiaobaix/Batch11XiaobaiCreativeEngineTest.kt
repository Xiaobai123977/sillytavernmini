package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.CreativeMessageExcerpt
import com.stmini.core.model.DomainResult
import com.stmini.core.model.EnaPlannerConfig
import com.stmini.core.model.EnaPlannerStyle
import com.stmini.core.model.SecondaryTextApiBinding
import com.stmini.core.model.SecondaryTextApiPurpose
import com.stmini.core.model.StoryActStatus
import com.stmini.core.model.StoryOutlineAct
import com.stmini.core.model.StoryOutlineDocument
import com.stmini.core.model.XiaobaiCreativeState
import com.stmini.core.model.XiaobaiCreativeStorePort
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch11XiaobaiCreativeEngineTest {

    // ---------- 上下文过滤 ----------

    @Test
    fun `context filter respects window hidden and char budget`() {
        val messages = (1..20).map { i ->
            CreativeMessageExcerpt(role = if (i % 2 == 0) "user" else "assistant", content = "标记[$i]内容".repeat(3))
        }
        val full = CreativeContextFilter.filterMessages(messages, windowFloors = 0, ignoreHidden = false, stripHtml = false, maxChars = 10_000)
        assertTrue(full.contains("标记[1]"))
        assertTrue(full.contains("标记[20]"))

        val windowed = CreativeContextFilter.filterMessages(messages, windowFloors = 4, ignoreHidden = false, stripHtml = false, maxChars = 10_000)
        assertFalse(windowed.contains("标记[1]"))
        assertTrue(windowed.contains("标记[20]"))

        val withHidden = messages + CreativeMessageExcerpt("user", "隐藏秘密", hidden = true)
        val ignoring = CreativeContextFilter.filterMessages(withHidden, windowFloors = 0, ignoreHidden = true, stripHtml = false, maxChars = 10_000)
        assertFalse(ignoring.contains("隐藏秘密"))
        val keeping = CreativeContextFilter.filterMessages(withHidden, windowFloors = 0, ignoreHidden = false, stripHtml = false, maxChars = 10_000)
        assertTrue(keeping.contains("隐藏秘密"))

        val tiny = CreativeContextFilter.filterMessages(messages, windowFloors = 0, ignoreHidden = false, stripHtml = false, maxChars = 30)
        assertTrue(tiny.length <= 30)
    }

    @Test
    fun `stripHtml removes script style div and code fences`() {
        val raw = "前文" +
            "<script>alert('x')</script>" +
            "<style>.a{color:red}</style>" +
            "<div class=\"box\"><p>嵌套段落</p></div>" +
            "中段" +
            "<!-- 注释 -->" +
            "\n\n\n后文"
        val stripped = CreativeContextFilter.stripHtmlAndFences(raw)
        assertFalse(stripped.contains("alert"))
        assertFalse(stripped.contains("color:red"))
        assertFalse(stripped.contains("嵌套段落"))
        assertFalse(stripped.contains("注释"))
        assertTrue(stripped.contains("前文"))
        assertTrue(stripped.contains("中段"))
        assertTrue(stripped.contains("后文"))
    }

    @Test
    fun `stripHtml drops fenced code blocks entirely`() {
        val fence = "`".repeat(3)
        val raw = "说明文字\n" + fence + "js\nconsole.log('secret-code');\n" + fence + "\n结尾"
        val stripped = CreativeContextFilter.stripHtmlAndFences(raw)
        assertFalse(stripped.contains("secret-code"))
        assertTrue(stripped.contains("说明文字"))
        assertTrue(stripped.contains("结尾"))
    }

    @Test
    fun `inline tags are removed but text kept`() {
        val stripped = CreativeContextFilter.stripHtmlAndFences("<b>加粗</b>与<i>斜体</i>")
        assertTrue(stripped.contains("加粗"))
        assertTrue(stripped.contains("斜体"))
        assertFalse(stripped.contains("<b>"))
    }

    // ---------- 副文本 API 绑定路由 ----------

    @Test
    fun `resolveSecondaryBinding prefers purpose override then default`() {
        val default = SecondaryTextApiBinding(temperature = 0.2)
        val outline = SecondaryTextApiBinding(poolEntryId = "pool-9", temperature = 1.1)
        val state = XiaobaiCreativeState(
            secondaryApiPresets = com.stmini.core.model.SecondaryTextApiPresets(
                defaultBinding = default,
                purposeOverrides = mapOf(SecondaryTextApiPurpose.STORY_OUTLINE to outline),
            ),
        )
        assertEquals(outline, XiaobaiCreativeSuiteEngine.resolveSecondaryBinding(state, SecondaryTextApiPurpose.STORY_OUTLINE))
        assertEquals(default, XiaobaiCreativeSuiteEngine.resolveSecondaryBinding(state, SecondaryTextApiPurpose.ENA_PLANNER))
        assertEquals(default, XiaobaiCreativeSuiteEngine.resolveSecondaryBinding(state, SecondaryTextApiPurpose.WORLD_INFO_RECOMMENDER))
    }

    // ---------- 大纲解析 ----------

    @Test
    fun `parseOutlineActs accepts json array format`() {
        val raw = "前置废话 [{\"act\":1,\"title\":\"开幕\",\"summary\":\"铺垫\",\"beats\":[\"相遇\"]},{\"act\":2,\"title\":\"转折\",\"summary\":\"冲突爆发\",\"beats\":[]}] 后续"
        val acts = XiaobaiCreativeSuiteEngine.parseOutlineActs(raw, emptyList())
        assertEquals(2, acts.size)
        assertEquals(1, acts[0].actNumber)
        assertEquals("开幕", acts[0].title)
        assertEquals("铺垫", acts[0].summary)
        assertEquals(listOf("相遇"), acts[0].keyBeats)
        assertEquals(StoryActStatus.PLANNED, acts[0].status)
    }

    @Test
    fun `parseOutlineActs falls back to numbered list`() {
        val raw = "1. 第一幕：启程\n简述 traveling\n2. 第二幕：对决\n高潮对抗"
        val acts = XiaobaiCreativeSuiteEngine.parseOutlineActs(raw, emptyList())
        assertEquals(2, acts.size)
        assertEquals("第一幕：启程", acts[0].title)
        assertTrue(acts[0].summary.contains("traveling"))
        assertTrue(acts[1].summary.contains("高潮对抗"))
    }

    @Test
    fun `parseOutlineActs overlays existing acts by number`() {
        val existing = listOf(
            StoryOutlineAct("keep-9", 9, "尾幕", "保留", status = StoryActStatus.COMPLETED),
            StoryOutlineAct("old-1", 1, "旧幕", "被覆盖"),
        )
        val raw = "[{\"act\":1,\"title\":\"新幕\",\"summary\":\"新版\",\"beats\":[]}]"
        val acts = XiaobaiCreativeSuiteEngine.parseOutlineActs(raw, existing)
        assertEquals(2, acts.size)
        assertEquals("新幕", acts.first { it.actNumber == 1 }.title)
        assertEquals("尾幕", acts.first { it.actNumber == 9 }.title)
        assertEquals(StoryActStatus.COMPLETED, acts.first { it.actNumber == 9 }.status)
    }

    @Test
    fun `parseOutlineActs returns empty on garbage`() {
        assertTrue(XiaobaiCreativeSuiteEngine.parseOutlineActs("完全无法解析的内容", emptyList()).isEmpty())
        assertTrue(XiaobaiCreativeSuiteEngine.parseOutlineActs("", emptyList()).isEmpty())
    }

    // ---------- Ena 规划解析 ----------

    @Test
    fun `parseEnaPlan extracts structured sections`() {
        val raw = "PLAN: 本轮推进到密室对峙。\nCONFLICT: 密码分歧\nCONFLICT: 信任危机\nFORESHADOW: 墙上的钟停了\nCHARACTER: 艾娜保持冷静\nCHARACTER: 贝克开始动摇"
        val plan = XiaobaiCreativeSuiteEngine.parseEnaPlan("chat-1", raw, 42L)
        assertEquals("chat-1", plan.chatId)
        assertTrue(plan.planText.contains("密室对峙"))
        assertEquals(listOf("密码分歧", "信任危机"), plan.conflictPoints)
        assertEquals(listOf("墙上的钟停了"), plan.foreshadowHooks)
        assertEquals(listOf("艾娜保持冷静", "贝克开始动摇"), plan.characterDirectives)
        assertFalse(plan.activeForInjection)
        assertEquals(42L, plan.generatedAtEpochMs)
    }

    @Test
    fun `parseEnaPlan without markers treats whole text as plan`() {
        val plan = XiaobaiCreativeSuiteEngine.parseEnaPlan("chat-2", "只是一段自由规划文本", 1L)
        assertEquals("只是一段自由规划文本", plan.planText)
        assertTrue(plan.conflictPoints.isEmpty())
    }

    // ---------- 合并注入预览 ----------

    @Test
    fun `combined injection preview requires enabled outline and active plan`() {
        val outline = StoryOutlineDocument("chat-1", premise = "前提", acts = listOf(StoryOutlineAct("a", 1, "开幕", "梗概", listOf("节拍"))), enabled = true, injectDepth = 2)
        val plan = com.stmini.core.model.EnaPlanSnapshot("chat-1", "本轮规划", activeForInjection = true)

        val empty = XiaobaiCreativeSuiteEngine.buildCombinedInjectionPreview("chat-1", XiaobaiCreativeState())
        assertFalse(empty.hasActiveOutline)
        assertFalse(empty.hasActiveEnaPlan)
        assertEquals("", empty.combinedPrompt)

        val both = XiaobaiCreativeSuiteEngine.buildCombinedInjectionPreview(
            "chat-1",
            XiaobaiCreativeState(outlinesByChat = mapOf("chat-1" to outline), enaPlansByChat = mapOf("chat-1" to plan)),
        )
        assertTrue(both.hasActiveOutline)
        assertTrue(both.hasActiveEnaPlan)
        assertTrue(both.outlineBlock.contains("<story_outline"))
        assertTrue(both.enaBlock.contains("<ena_plan>"))
        assertTrue(both.combinedPrompt.contains(both.outlineBlock))
        assertTrue(both.combinedPrompt.contains(both.enaBlock))

        val outlineDisabled = XiaobaiCreativeSuiteEngine.buildCombinedInjectionPreview(
            "chat-1",
            XiaobaiCreativeState(outlinesByChat = mapOf("chat-1" to outline.copy(enabled = false)), enaPlansByChat = mapOf("chat-1" to plan)),
        )
        assertFalse(outlineDisabled.hasActiveOutline)
        assertTrue(outlineDisabled.hasActiveEnaPlan)
    }

    @Test
    fun `injection preview is chatId isolated`() {
        val outline = StoryOutlineDocument("chat-A", acts = listOf(StoryOutlineAct("a", 1, "A幕", "")), enabled = true)
        val state = XiaobaiCreativeState(outlinesByChat = mapOf("chat-A" to outline))
        val previewA = XiaobaiCreativeSuiteEngine.buildCombinedInjectionPreview("chat-A", state)
        val previewB = XiaobaiCreativeSuiteEngine.buildCombinedInjectionPreview("chat-B", state)
        assertTrue(previewA.hasActiveOutline)
        assertFalse(previewB.hasActiveOutline)
        assertEquals("", previewB.combinedPrompt)
    }

    // ---------- 服务：CRUD、chatId 隔离与自动消费 ----------

    private class InMemoryStore : XiaobaiCreativeStorePort {
        var saved: XiaobaiCreativeState? = null
        override suspend fun load(): XiaobaiCreativeState = saved ?: XiaobaiCreativeState()
        override suspend fun save(state: XiaobaiCreativeState) { saved = state }
    }

    @Test
    fun `service crud and chat isolation`() = runBlocking {
        val store = InMemoryStore()
        var now = 1_000L
        val service = XiaobaiCreativeSuiteService(store) { now }
        service.restore()

        service.setOutlinePremise("chat-1", "前提一")
        service.addAct("chat-1", "幕一", "梗概")
        service.addAct("chat-2", "另一聊天的幕", "")
        now += 10

        var acts = service.state.value.outlinesByChat.getValue("chat-1").acts
        assertEquals(1, acts.size)
        assertEquals(StoryActStatus.PLANNED, acts[0].status)
        service.setActStatus("chat-1", acts[0].id, StoryActStatus.ACTIVE)
        assertEquals(StoryActStatus.ACTIVE, service.state.value.outlinesByChat.getValue("chat-1").acts[0].status)

        // chatId 严格隔离。
        assertEquals(1, service.state.value.outlinesByChat.getValue("chat-2").acts.size)
        service.deleteAct("chat-2", service.state.value.outlinesByChat.getValue("chat-2").acts[0].id)
        assertEquals(1, service.state.value.outlinesByChat.getValue("chat-1").acts.size)
        assertTrue(service.state.value.outlinesByChat.getValue("chat-2").acts.isEmpty())

        // 启用注入与预览。
        service.setOutlineEnabled("chat-1", true)
        assertTrue(service.injectionPreview("chat-1").hasActiveOutline)
        assertFalse(service.injectionPreview("chat-2").hasActiveOutline)
    }

    @Test
    fun `ena plan toggle consume and clear`() = runBlocking {
        val store = InMemoryStore()
        val service = XiaobaiCreativeSuiteService(store) { 5L }
        service.restore()

        val raw = "PLAN: 规划文本\nCONFLICT: 冲突"
        val invoker: suspend (String, String, SecondaryTextApiBinding) -> DomainResult<String> = { _, _, _ -> DomainResult.Ok(raw) }
        val result = service.generateEnaPlan("chat-1", "ctx", "", null, invoker)
        assertTrue(result is DomainResult.Ok)
        assertTrue(service.state.value.enaPlansByChat.containsKey("chat-1"))

        // 默认 autoConsumeAfterTurn=true → 消费后清除。
        assertTrue(service.state.value.enaConfig.autoConsumeAfterTurn)
        service.setEnaPlanActive("chat-1", true)
        assertTrue(service.injectionPreview("chat-1").hasActiveEnaPlan)
        service.consumeEnaPlanAfterTurn("chat-1")
        assertFalse(service.state.value.enaPlansByChat.containsKey("chat-1"))

        // autoConsumeAfterTurn=false → 消费保留。
        service.setEnaConfig { it.copy(autoConsumeAfterTurn = false) }
        service.generateEnaPlan("chat-1", "", "", null, invoker)
        service.consumeEnaPlanAfterTurn("chat-1")
        assertTrue(service.state.value.enaPlansByChat.containsKey("chat-1"))

        service.clearEnaPlan("chat-1")
        assertFalse(service.state.value.enaPlansByChat.containsKey("chat-1"))
    }

    @Test
    fun `generateOutline persists parsed acts and reports parse failure`() = runBlocking {
        val store = InMemoryStore()
        val service = XiaobaiCreativeSuiteService(store) { 7L }
        service.restore()

        val jsonInvoker: suspend (String, String, SecondaryTextApiBinding) -> DomainResult<String> = { _, _, _ ->
            DomainResult.Ok("[{\"act\":1,\"title\":\"开幕\",\"summary\":\"s\",\"beats\":[]},{\"act\":2,\"title\":\"高潮\",\"summary\":\"\",\"beats\":[\"决战\"]}]")
        }
        val ok = service.generateOutline("chat-1", "", "", jsonInvoker)
        assertTrue(ok is DomainResult.Ok)
        assertEquals(2, (ok as DomainResult.Ok).value.size)
        assertEquals(2, service.state.value.outlinesByChat.getValue("chat-1").acts.size)

        val garbageInvoker: suspend (String, String, SecondaryTextApiBinding) -> DomainResult<String> = { _, _, _ -> DomainResult.Ok("无法解析") }
        val err = service.generateOutline("chat-1", "", "", garbageInvoker)
        assertTrue(err is DomainResult.Err)

        val llmErrInvoker: suspend (String, String, SecondaryTextApiBinding) -> DomainResult<String> = { _, _, _ ->
            DomainResult.Err(com.stmini.core.model.DomainError.Cancelled("用户取消"))
        }
        val cancelled = service.generateOutline("chat-1", "", "", llmErrInvoker)
        assertTrue(cancelled is DomainResult.Err)
    }

    @Test
    fun `outline prompt includes premise existing acts context and direction`() {
        val doc = StoryOutlineDocument("chat-1", premise = "深海", acts = listOf(StoryOutlineAct("a", 1, "开幕", "梗概")))
        val (system, user) = XiaobaiCreativeSuiteEngine.buildOutlinePrompt("深海", doc, "上下文", "加强冲突")
        assertTrue(system.contains("JSON"))
        assertTrue(user.contains("深海"))
        assertTrue(user.contains("开幕"))
        assertTrue(user.contains("上下文"))
        assertTrue(user.contains("加强冲突"))
    }

    @Test
    fun `ena prompt reflects style and custom directive`() {
        val (sysTension, _) = XiaobaiCreativeSuiteEngine.buildEnaPlannerPrompt(EnaPlannerConfig(style = EnaPlannerStyle.TENSION_CONFLICT), null, "ctx", "hint")
        assertTrue(sysTension.contains("冲突"))
        val (sysCustom, userCustom) = XiaobaiCreativeSuiteEngine.buildEnaPlannerPrompt(EnaPlannerConfig(style = EnaPlannerStyle.CUSTOM, customDirective = "田园牧歌式"), null, "ctx", "hint")
        assertTrue(sysCustom.contains("田园牧歌式"))
        assertTrue(userCustom.contains("hint"))
    }
}
