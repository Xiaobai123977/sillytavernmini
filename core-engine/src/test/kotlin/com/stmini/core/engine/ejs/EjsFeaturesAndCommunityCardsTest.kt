package com.stmini.core.engine.ejs

import com.stmini.core.engine.worldinfo.WorldInfoDecoratorParser
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EjsFeaturesAndCommunityCardsTest {
    private val engine = EjsTemplateEngine()

    @Test
    fun `handleInitialVariables loads JSON and YAML entries with @@initial_variables and InitialVariables comment`() {
        val rawJsonContent = """
            @@initial_variables
            {
              "affection": 20,
              "location": "学院广场",
              "flags": { "met": true }
            }
        """.trimIndent()
        val parsed1 = WorldInfoDecoratorParser.parse(rawJsonContent)
        val entry1 = WorldInfoEntry(
            uid = "1",
            comment = "基础变量",
            content = parsed1.content,
            decorators = parsed1.decorators,
            source = "main_book",
        )

        val entry2 = WorldInfoEntry(
            uid = "2",
            comment = "[InitialVariables] YAML 扩展",
            content = """
                affection: <%= 20 + 15 %>
                inventory:
                  - 校徽
                  - 笔记本
            """.trimIndent(),
            source = "main_book",
        )

        val disabledEntry = WorldInfoEntry(
            uid = "3",
            comment = "[InitialVariables] Disabled",
            content = """{"affection": 999}""",
            disabled = true,
            source = "main_book",
        )

        val store = EjsVariableStore()
        val ctx = EjsEvaluationContext(
            variables = store,
            worldInfo = InMemoryEjsWorldInfoProvider(mapOf("main_book" to listOf(entry1, entry2, disabledEntry))),
        )

        val result = EjsFeatures.handleInitialVariables(ctx, engine = engine)
        assertTrue(result.errors.isEmpty(), result.errors.joinToString())
        assertEquals(listOf("1", "2"), result.processedEntryUids)
        assertEquals(EjsValue.Num(35.0), store.getVariable("affection"))
        assertEquals(EjsValue.Str("学院广场"), store.getVariable("location"))
        assertEquals(EjsValue.Bool(true), store.getVariable("flags.met"))
        val inv = (store.getVariable("inventory") as EjsValue.Arr).elements.map { EjsValues.toJsString(it) }
        assertEquals(listOf("校徽", "笔记本"), inv)
    }

    @Test
    fun `handleInjectPrompt supports pos, target, regex, outlet, probability, and @@if`() {
        val store = EjsVariableStore(
            localVars = EjsValue.Obj().apply {
                setProp("danger", EjsValue.Bool(true))
                setProp("mood", EjsValue.Str("紧张"))
            },
        )
        val entries = listOf(
            WorldInfoEntry(
                uid = "p0",
                comment = "@INJECT pos=0 role=system",
                content = "TOP_SYSTEM",
                order = 10,
            ),
            WorldInfoEntry(
                uid = "t1",
                comment = "@INJECT target=user index=-1 at=after role=system",
                content = "@@if getvar('danger')\n[警报] 情绪=<%= getvar('mood') %>",
                order = 20,
            ),
            WorldInfoEntry(
                uid = "t_skip",
                comment = "@INJECT target=user index=-1 at=before role=system",
                content = "@@if !getvar('danger')\nSHOULD_NOT_INJECT",
                order = 5,
            ),
            WorldInfoEntry(
                uid = "r1",
                comment = """@INJECT regex="密室" at=before role=system""",
                content = "[场景提示] 暗门已开启",
                order = 30,
            ),
            WorldInfoEntry(
                uid = "prob_fail",
                comment = "@INJECT pos=0 role=system",
                content = "LOW_PROB",
                useProbability = true,
                probability = 10.0,
            ),
            WorldInfoEntry(
                uid = "out1",
                comment = "@INJECT outlet=hud role=system",
                content = "HUD:<%= getvar('mood') %>",
                order = 1,
            ),
        )

        val ctx = EjsEvaluationContext(variables = store)
        val baseMessages = listOf(
            EjsPromptMessage("system", "System prompt {{outletPromptsInjected:hud}}"),
            EjsPromptMessage("user", "我们走进了密室"),
            EjsPromptMessage("assistant", "四周一片漆黑。"),
            EjsPromptMessage("user", "打开手电筒"),
        )

        // Deterministic roll = 50 -> passes 100% entries, fails 10% entry
        val res = EjsFeatures.handleInjectPrompt(
            messages = baseMessages,
            context = ctx,
            entries = entries,
            engine = engine,
            randomPercentProvider = { 50 },
        )

        assertEquals(4, res.injectedCount)
        assertEquals(listOf("HUD:紧张"), res.outlets["hud"])
        val rendered = res.messages.map { "${it.role}:${it.content}" }
        assertEquals(
            listOf(
                "system:TOP_SYSTEM",
                "system:System prompt HUD:紧张",
                "system:[场景提示] 暗门已开启",
                "user:我们走进了密室",
                "assistant:四周一片漆黑。",
                "user:打开手电筒",
                "system:[警报] 情绪=紧张",
            ),
            rendered,
        )
    }

    @Test
    fun `EjsInjectionSession handles ordering, postprocess, outlets, sticky ticks, and snapshots`() {
        val session = EjsInjectionSession()
        session.injectPrompt("rules", "Rule B", order = 20, sticky = 1, uid = "b")
        session.injectPrompt("rules", "Rule A", order = 10, sticky = 0, uid = "a")

        assertTrue(session.hasPromptsInjected("rules"))
        assertEquals(
            "Rule A\nRule B",
            session.getPromptsInjected("rules"),
        )
        assertEquals(
            "RULE A\nRULE B",
            session.getPromptsInjected(
                "rules",
                postprocess = listOf(EjsPostProcess(EjsValue.RegexVal("Rule", "g"), "RULE")),
            ),
        )

        session.setForceOutlet(true)
        val placeholder = session.getPromptsInjected("rules")
        assertEquals("{{outletPromptsInjected:rules}}", placeholder)
        assertEquals("Header\nRule A\nRule B", session.applyOutletPromptsInjected("Header\n$placeholder"))

        val snap = session.exportSnapshot()
        val restored = EjsInjectionSession(snap)
        restored.tickSticky(1)
        // sticky 0 -> -1 (removed), sticky 1 -> 0 (kept)
        assertEquals("Rule B", restored.getPromptsInjected("rules"))
        restored.tickSticky(1)
        assertFalse(restored.hasPromptsInjected("rules"))
    }

    @Test
    fun `EjsTempRegexManager activates, filters, applies with JS callback, and deactivates sticky rules`() {
        val ctx = EjsEvaluationContext()
        val tpl = """
            <%
            activateRegex(/\[secret:([^\]]+)\]/g, (_, inner) => `(${'$'}{inner.toUpperCase()})`, {
                uuid: "r1",
                generate: true,
                worldinfo: true,
                sticky: 2,
                order: 10
            });
            const out = applyRegex("Find [secret:key] and [secret:map]", { generate: true, worldinfo: true });
            %>
            <%= out %>
        """.trimIndent()

        assertEquals("Find (KEY) and (MAP)", engine.evalTemplate(tpl, ctx).trim())
        ctx.tempRegex.deactivateRegex(EjsTempRegexQuery(uuid = "r1"), count = 1)
        assertEquals(1, ctx.tempRegex.getGenerateEntries().size)
        ctx.tempRegex.deactivateRegex(EjsTempRegexQuery(uuid = "r1"), count = 1)
        assertTrue(ctx.tempRegex.getGenerateEntries().isEmpty())
    }

    @Test
    fun `host data providers expose getwi, getchr, getchat, matchChat, getpreset, getqr, getModel, and define`() {
        val wiEntries = listOf(
            WorldInfoEntry(
                uid = "10",
                comment = "魔法系统",
                key = listOf("魔法"),
                content = "魔力上限: <%= getvar('max_mp', { defaults: 100 }) %> (来自 {{char}})",
                source = "world1",
            ),
        )
        val host = SimpleEjsHostDataProvider(
            userName = "旅行者",
            charName = "露娜",
            generatingModel = "claude-3-7-sonnet",
            messages = listOf(
                EjsChatMessage(0, "user", "你好，我想学习魔法"),
                EjsChatMessage(1, "assistant", "欢迎来到高塔！"),
            ),
            characters = listOf(
                EjsCharacterInfo(
                    name = "露娜",
                    description = "银发占星师",
                    personality = "冷静温柔",
                ),
            ),
            presetPrompts = listOf(
                EjsPresetPrompt("style", "文风规则", "使用细腻的文学描写。"),
            ),
            quickReplySets = listOf(
                EjsQuickReplySet("常用", listOf(EjsQuickReplyItem("状态栏", "当前模型: <%= getModel() %>"))),
            ),
            slashCommandHandler = { cmd -> "exec:$cmd" },
        )

        val ctx = EjsEvaluationContext(
            variables = EjsVariableStore(localVars = EjsValue.Obj().apply { setProp("max_mp", EjsValue.Num(250.0)) }),
            hostData = host,
            worldInfo = InMemoryEjsWorldInfoProvider(mapOf("world1" to wiEntries)),
            macroExpander = EjsMacroExpander { it.replace("{{char}}", host.charName) },
        )

        val tpl = """
            <%
            define("fmt", (label, val) => `${'$'}{label}=${'$'}{val}`);
            const wi = await getwi("world1", "魔法系统");
            const matched = matchChat(/学习魔法/, { start: -2, role: "user" });
            const preset = await getpreset("文风规则");
            const qr = await getqr("常用", "状态栏");
            const chr = await getchr("露娜", "<%- name %>:<%- personality %>");
            const activated = await activateWorldInfoByKeywords("我想学习魔法", { force: true });
            %>
            <%= fmt("WI", wi) %>
            <%= fmt("MATCH", matched) %>
            <%= fmt("CHAT0", getchat(0, "user")) %>
            <%= fmt("PRESET", preset) %>
            <%= fmt("QR", qr) %>
            <%= fmt("CHR", chr) %>
            <%= fmt("MODEL", model) %>
            <%= fmt("ACT", activated.length) %>
            <%= fmt("CMD", await execute("/echo hi")) %>
        """.trimIndent()

        val result = engine.evalTemplateSafe(tpl, ctx)
        assertTrue(result.success, result.error?.message)
        val lines = result.output.trim().lines().map { it.trim() }
        assertEquals("WI=魔力上限: 250 (来自 露娜)", lines[0])
        assertEquals("MATCH=true", lines[1])
        assertEquals("CHAT0=你好，我想学习魔法", lines[2])
        assertEquals("PRESET=使用细腻的文学描写。", lines[3])
        assertEquals("QR=当前模型: claude-3-7-sonnet", lines[4])
        assertEquals("CHR=露娜:冷静温柔", lines[5])
        assertEquals("MODEL=claude-3-7-sonnet", lines[6])
        assertEquals("ACT=1", lines[7])
        assertEquals("CMD=exec:/echo hi", lines[8])
        assertEquals(1, result.activatedWorldInfo.size)
    }

    @Test
    fun `renders realistic Chinese ST-Prompt-Template RPG status card template`() {
        val store = EjsVariableStore(
            initialVars = EjsJsonPatch.parseJsonLenient(
                """
                {
                  "日期": "第3天 · 夜晚",
                  "角色": {
                    "好感度": 65,
                    "状态": "微醺",
                    "装备": ["银色怀表", "风衣"]
                  }
                }
                """.trimIndent(),
            ) as EjsValue.Obj,
        )
        val ctx = EjsEvaluationContext(variables = store)

        val cardTemplate = """
            <%_
            const favor = getvar("角色.好感度", { defaults: 0 });
            const relation = favor >= 80 ? "恋人" : (favor >= 50 ? "信赖" : "陌生");
            const items = getvar("角色.装备", { defaults: [] });
            _%>
            <status_panel>
            时间：<%= getvar("日期") %>
            关系：<%= relation %>（好感度 <%= favor %>/100）
            状态：<%= getvar("角色.状态") %>
            <% if (items.length > 0) { -%>
            随身物品：<%= items.map((x, i) => `${'$'}{i + 1}.${'$'}{x}`).join(" / ") %>
            <% } -%>
            <% if (favor >= 60) { -%>
            [行为指令] 她对你的态度明显软化，会主动靠近。
            <% } else { -%>
            [行为指令] 她仍保持礼貌的距离。
            <% } -%>
            </status_panel>
        """.trimIndent()

        val output = engine.evalTemplate(cardTemplate, ctx).trim()
        val expected = """
            <status_panel>
            时间：第3天 · 夜晚
            关系：信赖（好感度 65/100）
            状态：微醺
            随身物品：1.银色怀表 / 2.风衣
            [行为指令] 她对你的态度明显软化，会主动靠近。
            </status_panel>
        """.trimIndent()

        assertEquals(expected, output)
    }
}
