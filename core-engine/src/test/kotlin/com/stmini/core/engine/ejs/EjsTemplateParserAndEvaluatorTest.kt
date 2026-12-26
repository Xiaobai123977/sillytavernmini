package com.stmini.core.engine.ejs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EjsTemplateParserAndEvaluatorTest {
    private val engine = EjsTemplateEngine()

    @Test
    fun `renders plain text without tags via fast path`() {
        val text = "Hello, plain prompt with <xml>tags</xml> and no ejs."
        assertEquals(text, engine.evalTemplate(text))
    }

    @Test
    fun `supports all standard EJS tags and ST-Prompt-Template unescaped default`() {
        val tpl = """
            <%# comment ignored %>
            <% const tag = "<status>OK</status>"; %>
            Default: <%= tag %>
            Raw: <%- tag %>
            Literal: <%%= notEvaluated %%>
            Print: <% print("A", null, undefined, "B"); %>
        """.trimIndent()

        val defaultOut = engine.evalTemplate(tpl)
        assertTrue(defaultOut.contains("Default: <status>OK</status>"))
        assertTrue(defaultOut.contains("Raw: <status>OK</status>"))
        assertTrue(defaultOut.contains("Literal: <%= notEvaluated %>"))
        assertTrue(defaultOut.contains("Print: AB"))

        val escapedOut = engine.evalTemplate(tpl, options = EjsOptions(escapeHtml = true))
        assertTrue(escapedOut.contains("Default: &lt;status&gt;OK&lt;/status&gt;"))
        assertTrue(escapedOut.contains("Raw: <status>OK</status>"))
    }

    @Test
    fun `supports whitespace slurping with underscore and dash closers`() {
        val tpl = "Line1\n   <%_ const x = 1; _%>   \nLine2\n<% const y = 2; -%>\nLine3"
        val out = engine.evalTemplate(tpl)
        assertEquals("Line1\nLine2\nLine3", out)
    }

    @Test
    fun `supports balanced nested tags inside scriptlet strings`() {
        val tpl = """<% const sub = "<%= 1 + 2 %>"; %><%= evalTemplate(sub) %>"""
        assertEquals("3", engine.evalTemplate(tpl))
    }

    @Test
    fun `supports full JS subset control flow, destructuring, closures, and Chinese identifiers`() {
        val tpl = """
            <%
            const 好感度 = 85;
            const { name, stats: [hp, mp = 50], ...rest } = { name: "艾琳", stats: [120], title: "法师" };
            let sum = 0;
            for (let i = 1; i <= 5; i++) {
                if (i === 3) continue;
                sum += i;
            }
            let prod = 1;
            let k = 1;
            while (k <= 4) {
                prod *= k++;
            }
            let doCount = 0;
            do { doCount++; } while (doCount < 2);

            const makeAdder = (base) => (x = 1) => base + x;
            const add10 = makeAdder(10);

            let rank = "";
            switch (true) {
                case 好感度 >= 80:
                    rank = "亲密";
                    break;
                default:
                    rank = "普通";
            }

            let caught = "";
            try {
                throw new Error("boom");
            } catch (err) {
                caught = err.message;
            } finally {
                caught += "!";
            }

            const obj = { a: 1, b: 2 };
            const keys = [];
            for (const key in obj) keys.push(key);
            const vals = [];
            for (const v of [10, 20, 30]) vals.push(v);

            const maybe = null;
            const safeVal = maybe?.nested.fn() ?? "fallback";
            let n = null;
            n ??= "assigned";
            %>
            <%= `${'$'}{name}(${'$'}{rest.title}): HP=${'$'}{hp} MP=${'$'}{mp} sum=${'$'}{sum} prod=${'$'}{prod} do=${'$'}{doCount} add=${'$'}{add10(5)} rank=${'$'}{rank} err=${'$'}{caught} keys=${'$'}{keys.join(',')} vals=${'$'}{vals.join('+')} safe=${'$'}{safeVal} n=${'$'}{n}` %>
        """.trimIndent()

        val out = engine.evalTemplate(tpl).trim()
        assertEquals(
            "艾琳(法师): HP=120 MP=50 sum=12 prod=24 do=2 add=15 rank=亲密 err=boom! keys=a,b vals=10+20+30 safe=fallback n=assigned",
            out,
        )
    }

    @Test
    fun `supports async and await syntax seamlessly`() {
        val tpl = """
            <%
            async function doubleAsync(v) {
                return await (v * 2);
            }
            const res = await doubleAsync(21);
            %>
            <%= res %>
        """.trimIndent()
        assertEquals("42", engine.evalTemplate(tpl).trim())
    }

    @Test
    fun `supports String, Array, Object, Math, JSON, RegExp, and Lodash built-ins`() {
        val tpl = """
            <%
            const s = "  Hello, World!  ".trim().toLowerCase().replace(/world/i, (m) => m.toUpperCase());
            const nums = [3, 1, 4, 1, 5].filter(x => x > 1).map(x => x * 2).sort((a, b) => a - b);
            const total = nums.reduce((acc, x) => acc + x, 0);
            const pairs = Object.entries({ x: 1, y: 2 }).map(([k, v]) => `${'$'}{k}=${'$'}{v}`).join("&");
            const deep = { a: { b: [10, 20] } };
            const clone = _.cloneDeep(deep);
            _.set(clone, "a.b[1]", 99);
            const clamped = _.clamp(150, 0, 100);
            const eq = _.isEqual({ a: [1, 2] }, { a: [1, 2] });
            const jsonStr = JSON.stringify({ ok: true, count: Math.floor(3.9) });
            const regexOk = /^hello,\s+WORLD!$/i.test(s);
            %>
            <%= `${'$'}{s}|${'$'}{nums.join(',')}|${'$'}{total}|${'$'}{pairs}|${'$'}{_.get(deep, 'a.b[1]')}|${'$'}{_.get(clone, 'a.b[1]')}|${'$'}{clamped}|${'$'}{eq}|${'$'}{jsonStr}|${'$'}{regexOk}` %>
        """.trimIndent()

        assertEquals(
            "hello, WORLD!|6,8,10|24|x=1&y=2|20|99|100|true|{\"ok\":true,\"count\":3}|true",
            engine.evalTemplate(tpl).trim(),
        )
    }

    @Test
    fun `enforces step limit on infinite loops`() {
        val tpl = "<% while (true) {} %>"
        val ex = assertThrows(EjsLimitExceededException::class.java) {
            engine.evalTemplate(tpl, options = EjsOptions(maxSteps = 500))
        }
        assertTrue(ex.message!!.contains("maximum execution steps"))
    }

    @Test
    fun `enforces call stack depth limit on infinite recursion`() {
        val tpl = "<% function f(n) { return f(n + 1); } f(0); %>"
        val ex = assertThrows(EjsLimitExceededException::class.java) {
            engine.evalTemplate(tpl, options = EjsOptions(maxCallDepth = 16))
        }
        assertTrue(ex.message!!.contains("call stack depth"))
    }

    @Test
    fun `enforces output buffer length limit`() {
        val tpl = "<% for (let i = 0; i < 100; i++) { %><%= '0123456789' %><% } %>"
        assertThrows(EjsLimitExceededException::class.java) {
            engine.evalTemplate(tpl, options = EjsOptions(maxOutputLength = 100))
        }
    }

    @Test
    fun `reports clear line and snippet diagnostics on syntax errors and unclosed tags`() {
        val unclosed = "line1\n<% const a = 1;\nline3"
        val err1 = assertThrows(EjsSyntaxException::class.java) {
            engine.evalTemplate(unclosed)
        }
        assertEquals(2, err1.line)
        assertNotNull(err1.snippet)

        val badJs = "line1\nline2\n<% const = ; %>\nline4"
        val res = engine.evalTemplateSafe(badJs)
        assertFalse(res.success)
        assertTrue(res.error is EjsSyntaxException)
        assertEquals(3, res.error?.line)
        assertNotNull(res.error?.snippet)
    }

    @Test
    fun `reuses compiled template across multiple evaluations`() {
        val compiled = engine.compile("Hello, <%= name %>! Score: <%= score * 2 %>")
        val r1 = engine.evalCompiled(
            compiled,
            EjsEvaluationContext(extraGlobals = mapOf("name" to EjsValue.Str("Alice"), "score" to EjsValue.Num(10.0))),
        )
        val r2 = engine.evalCompiled(
            compiled,
            EjsEvaluationContext(extraGlobals = mapOf("name" to EjsValue.Str("Bob"), "score" to EjsValue.Num(25.0))),
        )
        assertEquals("Hello, Alice! Score: 20", r1)
        assertEquals("Hello, Bob! Score: 50", r2)
    }
}
