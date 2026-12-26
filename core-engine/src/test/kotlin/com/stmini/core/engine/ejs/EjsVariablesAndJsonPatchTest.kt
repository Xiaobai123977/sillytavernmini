package com.stmini.core.engine.ejs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EjsVariablesAndJsonPatchTest {
    private val engine = EjsTemplateEngine()

    @Test
    fun `supports multi-scope variable precedence, mutations, flags, and snapshots`() {
        val store = EjsVariableStore(
            globalVars = EjsValue.Obj().apply {
                setProp("theme", EjsValue.Str("dark"))
                setProp("shared", EjsValue.Str("from-global"))
            },
            initialVars = EjsValue.Obj().apply {
                setProp("shared", EjsValue.Str("from-initial"))
                setProp("hp", EjsValue.Num(100.0))
            },
            localVars = EjsValue.Obj().apply {
                setProp("shared", EjsValue.Str("from-local"))
                setProp("gold", EjsValue.Num(50.0))
            },
            messageVars = EjsValue.Obj().apply {
                setProp("turn", EjsValue.Num(3.0))
            },
        )
        val ctx = EjsEvaluationContext(variables = store)

        val tpl = """
            <%
            const mergedShared = getvar("shared");
            const globalShared = getGlobalVar("shared");
            const localShared = getLocalVar("shared");
            const hasHp = hasvar("hp");
            setGlobalVar("lang", "zh-CN");
            setLocalVar("player.name", "勇者");
            const oldGold = setvar("gold", 80, { scope: "local", results: "old" });
            const nxSkipped = setvar("gold", 999, { scope: "local", flags: "nx" });
            const hpAfter = decvar("hp", 30, { outscope: "message", min: 0 });
            const turnAfter = incvar("turn", 2, { outscope: "message", max: 4 });
            setvar("bag", ["剑"], "local");
            insvar("bag", "盾", undefined, "local");
            delvar("bag", "剑", "local");
            %>
            <%= `${'$'}{mergedShared}|${'$'}{globalShared}|${'$'}{localShared}|${'$'}{hasHp}|${'$'}{oldGold}|${'$'}{nxSkipped}|${'$'}{hpAfter}|${'$'}{turnAfter}|${'$'}{getLocalVar("player.name")}|${'$'}{getLocalVar("bag").join(",")}` %>
        """.trimIndent()

        val res = engine.evalTemplateSafe(tpl, ctx)
        assertTrue(res.success, res.error?.message)
        assertEquals(
            "from-local|from-global|from-local|true|50|undefined|70|4|勇者|盾",
            res.output.trim(),
        )

        val snap = res.variableSnapshot
        assertEquals(EjsValue.Str("zh-CN"), snap.global.getProp("lang"))
        assertEquals(EjsValue.Num(80.0), snap.local.getProp("gold"))
        assertEquals(EjsValue.Num(70.0), snap.message.getProp("hp"))
        assertEquals(EjsValue.Num(4.0), snap.message.getProp("turn"))
        assertTrue(EjsVariableScope.GLOBAL in snap.modifiedScopes)
        assertTrue(EjsVariableScope.LOCAL in snap.modifiedScopes)
        assertTrue(EjsVariableScope.MESSAGE in snap.modifiedScopes)
        assertFalse(EjsVariableScope.INITIAL in snap.modifiedScopes)
    }

    @Test
    fun `lenient parseJSON repairs fenced, commented, single-quoted, unquoted-key, trailing-comma JSON`() {
        val messy = """
            ```json
            {
              // line comment
              name: 'Alice',
              /* block comment */
              active: True,
              empty: None,
              tags: ['mage', 'healer',],
              meta: { score: 99, },
            }
            ```
        """.trimIndent()

        val parsed = EjsJsonPatch.parseJsonLenient(messy) as EjsValue.Obj
        assertEquals(EjsValue.Str("Alice"), parsed.getProp("name"))
        assertEquals(EjsValue.Bool(true), parsed.getProp("active"))
        assertEquals(EjsValue.Null, parsed.getProp("empty"))
        assertEquals(2, (parsed.getProp("tags") as EjsValue.Arr).elements.size)
        assertEquals(EjsValue.Num(99.0), (parsed.getProp("meta") as EjsValue.Obj).getProp("score"))
    }

    @Test
    fun `RFC 6902 jsonPatch supports all 6 operations, JSON Pointer escapes, and array append`() {
        val original = EjsJsonPatch.parseJsonLenient(
            """
            {
              "name": "Alice",
              "hp": 100,
              "items": ["potion"],
              "meta": { "a/b": 1, "c~d": 2, "old": "val" }
            }
            """.trimIndent(),
        )

        val patch = EjsJsonPatch.parseJsonLenient(
            """
            [
              { "op": "test", "path": "/name", "value": "Alice" },
              { "op": "replace", "path": "/hp", "value": 85 },
              { "op": "add", "path": "/items/-", "value": "sword" },
              { "op": "add", "path": "/items/0", "value": "shield" },
              { "op": "replace", "path": "/meta/a~1b", "value": 42 },
              { "op": "copy", "from": "/meta/c~0d", "path": "/copiedTilde" },
              { "op": "move", "from": "/meta/old", "path": "/movedKey" },
              { "op": "remove", "path": "/name" }
            ]
            """.trimIndent(),
        )

        val patched = EjsJsonPatch.applyJsonPatch(original, patch) as EjsValue.Obj

        // Original must remain unmutated
        assertEquals(EjsValue.Str("Alice"), (original as EjsValue.Obj).getProp("name"))
        assertEquals(EjsValue.Num(100.0), original.getProp("hp"))

        // Verify all 6 operations on patched doc
        assertFalse(patched.hasOwn("name"))
        assertEquals(EjsValue.Num(85.0), patched.getProp("hp"))
        val items = (patched.getProp("items") as EjsValue.Arr).elements.map { EjsValues.toJsString(it) }
        assertEquals(listOf("shield", "potion", "sword"), items)
        val meta = patched.getProp("meta") as EjsValue.Obj
        assertEquals(EjsValue.Num(42.0), meta.getProp("a/b"))
        assertFalse(meta.hasOwn("old"))
        assertEquals(EjsValue.Num(2.0), patched.getProp("copiedTilde"))
        assertEquals(EjsValue.Str("val"), patched.getProp("movedKey"))
    }

    @Test
    fun `RFC 6902 test failure aborts patch and returns original document`() {
        val original = EjsJsonPatch.parseJsonLenient("""{"hp": 100}""")
        val failingPatch = EjsJsonPatch.parseJsonLenient(
            """
            [
              { "op": "replace", "path": "/hp", "value": 10 },
              { "op": "test", "path": "/hp", "value": 999 }
            ]
            """.trimIndent(),
        )
        val result = EjsJsonPatch.applyJsonPatch(original, failingPatch) as EjsValue.Obj
        assertEquals(EjsValue.Num(100.0), result.getProp("hp"))
    }

    @Test
    fun `patchVariables updates variable store via EJS script with lenient JSON string`() {
        val store = EjsVariableStore(
            localVars = EjsValue.Obj().apply {
                setProp(
                    "state",
                    EjsJsonPatch.parseJsonLenient("""{ "hp": 100, "buffs": ["shield"] }"""),
                )
            },
        )
        val ctx = EjsEvaluationContext(variables = store)
        val tpl = """
            <%
            patchVariables("state", `
              [
                { op: 'replace', path: '/hp', value: 75 },
                { op: 'add', path: '/buffs/-', value: 'haste' },
              ]
            `, { scope: "local" });
            const st = getLocalVar("state");
            %>
            HP=<%= st.hp %> Buffs=<%= st.buffs.join(",") %>
        """.trimIndent()

        assertEquals("HP=75 Buffs=shield,haste", engine.evalTemplate(tpl, ctx).trim())
    }

    @Test
    fun `parseYamlLite parses nested objects, lists, inline collections, and comments`() {
        val yaml = """
            # Hero initial stats
            hero:
              name: "莉莉丝"
              level: 5
              alive: true
              tags: [法师, 精灵]
              inventory:
                - 魔杖
                - 回复药水
        """.trimIndent()

        val root = EjsJsonPatch.parseYamlLite(yaml) as EjsValue.Obj
        val hero = root.getProp("hero") as EjsValue.Obj
        assertEquals(EjsValue.Str("莉莉丝"), hero.getProp("name"))
        assertEquals(EjsValue.Num(5.0), hero.getProp("level"))
        assertEquals(EjsValue.Bool(true), hero.getProp("alive"))
        assertEquals(2, (hero.getProp("tags") as EjsValue.Arr).elements.size)
        val inv = (hero.getProp("inventory") as EjsValue.Arr).elements.map { EjsValues.toJsString(it) }
        assertEquals(listOf("魔杖", "回复药水"), inv)
    }
}
