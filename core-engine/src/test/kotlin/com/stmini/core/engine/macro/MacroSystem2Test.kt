package com.stmini.core.engine.macro

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MacroSystem2Test {
    private val fixedClock: Clock = Clock.fixed(Instant.parse("2024-02-05T13:04:30Z"), ZoneOffset.UTC)

    @Test fun `escapes braces and argument separators cleanly`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Alice", user = "Bob")

        assertEquals("{{user}}", engine.evaluate("""\{{user}}""", ctx).text)
        assertEquals("{{user}}", engine.evaluate("""\{\{user\}\}""", ctx).text)
        assertEquals("b::a", engine.evaluate("""{{reverse::a\::b}}""", ctx).text)
        assertEquals("}}a", engine.evaluate("""{{reverse::a\}}}}""", ctx).text)
        assertEquals("tset { ym", engine.evaluate("{{reverse::my { test}}", ctx).text)
        assertEquals("tset } ym", engine.evaluate("{{reverse::my } test}}", ctx).text)
        assertEquals("B::a", engine.evaluate("""{{reverse::a\::{{char}}}}""", MacroContext(char = "B")).text)
    }

    @Test fun `handles surrounding braces and recovers from malformed or unterminated macros`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Character", user = "User")

        assertEquals("{Character", engine.evaluate("{{{char}}", ctx).text)
        assertEquals("Character}", engine.evaluate("{{char}}}", ctx).text)
        assertEquals("{Character}", engine.evaluate("{{{char}}}", ctx).text)
        assertEquals("{{Character", engine.evaluate("{{{{char}}", ctx).text)
        assertEquals("Character}}", engine.evaluate("{{char}}}}", ctx).text)
        assertEquals("{{Character}}", engine.evaluate("{{{{char}}}}", ctx).text)
        assertEquals("Test {{ hehe User", engine.evaluate("Test {{ hehe {{user}}", ctx).text)
        assertEquals("Test {{§§ hehe User", engine.evaluate("Test {{§§ hehe {{user}}", ctx).text)
        assertEquals("Foo }} User", engine.evaluate("Foo }} {{user}}", ctx).text)
        assertEquals("Before {{ hehe After", engine.evaluate("Before {{ hehe After", ctx).text)
    }

    @Test fun `supports double-colon, single-colon, equals, and whitespace argument separators`() {
        val engine = MacroEngine()
        val ctx = MacroContext(random = Random(42))

        assertEquals("cba", engine.evaluate("{{reverse::abc}}", ctx).text)
        assertEquals("cba", engine.evaluate("{{reverse:abc}}", ctx).text)
        assertEquals("fed::cba", engine.evaluate("{{reverse:abc::def}}", ctx).text)
        assertEquals("fed:cba", engine.evaluate("{{reverse:abc:def}}", ctx).text)
        assertEquals("fed cba", engine.evaluate("{{reverse abc def}}", ctx).text)
        assertEquals("cba", engine.evaluate("{{reverse=abc}}", ctx).text)
        assertEquals("1", engine.evaluate("{{roll 1d1}}", ctx).text)
        assertEquals("4", engine.evaluate("{{roll=2d1+2}}", ctx).text)
        assertEquals("3", engine.evaluate("{{roll::1d1+2}}", ctx).text)
    }

    @Test fun `parses and exposes all macro execution flags`() {
        val registry = MacroRegistry.createDefault()
        registry.registerMacro("flag-probe") { ctx ->
            val names = buildList {
                if (ctx.flags.immediate) add("immediate")
                if (ctx.flags.delayed) add("delayed")
                if (ctx.flags.reevaluate) add("reevaluate")
                if (ctx.flags.filter) add("filter")
                if (ctx.flags.closingBlock) add("closingBlock")
                if (ctx.flags.preserveWhitespace) add("preserveWhitespace")
            }
            "${names.joinToString("+")}|${ctx.flags.raw.joinToString(",")}"
        }
        val engine = MacroEngine(registry)

        assertEquals("|", engine.evaluate("{{flag-probe}}").text)
        assertEquals("immediate|!", engine.evaluate("{{!flag-probe}}").text)
        assertEquals("delayed|?", engine.evaluate("{{?flag-probe}}").text)
        assertEquals("reevaluate|~", engine.evaluate("{{~flag-probe}}").text)
        assertEquals("filter|>", engine.evaluate("{{>flag-probe}}").text)
        assertEquals("preserveWhitespace|#", engine.evaluate("{{#flag-probe}}").text)
        assertEquals("immediate+delayed+filter|!,?,>", engine.evaluate("{{ ! ? > flag-probe }}").text)
        assertEquals("olleh", engine.evaluate("{{!reverse::hello}}").text)
        assertEquals("Hello User!", engine.evaluate("Hello {{#user}}!", MacroContext(user = "User")).text)
    }

    @Test fun `supports scoped macros, preserveWhitespace flag, dedent, and unmatched closing tags`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Character", user = "User")

        assertEquals("Hello User!", engine.evaluate("{{setvar::g}}Hello {{user}}!{{/setvar}}{{getvar::g}}", ctx).text)
        assertEquals("olleh", engine.evaluate("{{reverse}}hello{{/reverse}}", ctx).text)
        assertEquals("hello world", engine.evaluate("{{trim}}\n  hello world  \n{{/trim}}", ctx).text)
        assertEquals("[]", engine.evaluate("{{setvar::ws}}   {{/setvar}}[{{getvar::ws}}]", ctx).text)
        assertEquals("[   ]", engine.evaluate("{{#setvar::ws}}   {{/setvar}}[{{getvar::ws}}]", ctx).text)

        // Dedent consistent indentation in scoped block
        val indented = engine.evaluate("{{if true}}\n    # Heading\n    Body line\n{{/if}}", ctx).text
        assertEquals("# Heading\nBody line", indented)

        // Nested scoped macros and scoped macros inside arguments
        assertEquals("AA|BB|C", engine.evaluate("{{setvar::l1}}A{{setvar::l2}}B{{setvar::l3}}C{{/setvar}}B{{/setvar}}A{{/setvar}}{{getvar::l1}}|{{getvar::l2}}|{{getvar::l3}}", ctx).text)
        assertEquals("olleh", engine.evaluate("{{setvar::v::{{reverse}}hello{{/reverse}}}}{{getvar::v}}", ctx).text)
        assertEquals("correct", engine.evaluate("{{setvar::v::{{if 0}}wrong{{else}}correct{{/if}}}}{{getvar::v}}", ctx).text)

        // Unmatched closing tags and invalid-arity scoped macros stay raw
        assertEquals("{{/unknown}}", engine.evaluate("{{/unknown}}", ctx).text)
        assertEquals("{{/user}}", engine.evaluate("{{/user}}", ctx).text)
        assertEquals("{{user}}Hello Character!{{/user}}", engine.evaluate("{{user}}Hello {{char}}!{{/user}}", ctx).text)
        assertEquals("{{setvar::x::a}}extra{{/setvar}}", engine.evaluate("{{setvar::x::a}}extra{{/setvar}}{{getvar::x}}", ctx).text)
    }

    @Test fun `if and else perform delayed evaluation with strict branch isolation`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Alice", user = "Bob")

        // Branch isolation: untaken branch must NOT run setvar
        val falseRes = engine.evaluate(
            "{{if false}}{{setvar::leaked::1}}bad{{else}}{{setvar::chosen::2}}good{{/if}}",
            ctx,
        )
        assertEquals("good", falseRes.text)
        assertNull(falseRes.localVariables["leaked"])
        assertEquals("2", falseRes.localVariables["chosen"])

        val trueRes = engine.evaluate(
            "{{if true}}{{setvar::chosen::1}}yes{{else}}{{setvar::leaked::2}}no{{/if}}",
            ctx,
        )
        assertEquals("yes", trueRes.text)
        assertEquals("1", trueRes.localVariables["chosen"])
        assertNull(trueRes.localVariables["leaked"])

        // Falsy literals, negation, macro-name auto-resolution, variable shorthand condition
        assertEquals("", engine.evaluate("{{if::0::hidden}}{{if::off::hidden}}{{if::false::hidden}}{{if::::hidden}}", ctx).text)
        assertEquals("shown", engine.evaluate("{{if !false}}shown{{/if}}", ctx).text)
        assertEquals("Name: Alice", engine.evaluate("{{if char}}Name: {{char}}{{/if}}", ctx).text)
        assertEquals("[end]", engine.evaluate("{{if noop}}hidden{{/if}}[end]", ctx).text)
        assertEquals("yes", engine.evaluate("{{setvar::flag::1}}{{if .flag}}yes{{else}}no{{/if}}", ctx).text)
        assertEquals("no", engine.evaluate("{{setvar::flag::0}}{{if .flag}}yes{{else}}no{{/if}}", ctx).text)
        assertEquals("yes", engine.evaluate("{{setglobalvar::gf::on}}{{if \$gf}}yes{{/if}}", ctx).text)
        assertEquals("negated", engine.evaluate("{{if ! .missing}}negated{{/if}}", ctx).text)

        // Nested if/else and inline if inside scoped if with else
        assertEquals("ACD", engine.evaluate("{{if true}}A{{if false}}B{{else}}C{{/if}}D{{else}}E{{/if}}", ctx).text)
        assertEquals("E", engine.evaluate("{{if false}}A{{if true}}B{{else}}C{{/if}}D{{else}}E{{/if}}", ctx).text)
        assertEquals("inner-ok", engine.evaluate("{{if true}}{{if::true::inner-ok}}{{else}}outer-else{{/if}}", ctx).text)

        // Stray {{else}} is stripped by post-processor
        assertEquals("AB", engine.evaluate("A{{else}}B", ctx).text)
    }

    @Test fun `comments and CCv3 CBS macros evaluate cleanly without side effects`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Aria", user = "Kael", random = Random(7))

        // Comments & hidden_key must not execute nested macros
        val commentRes = engine.evaluate(
            "A{{// {{setvar::c1::1}} }}B{{//}}{{setvar::c2::1}}multi\nline{{///}}C{{//}}x{{////}}D{{comment::{{setvar::c3::1}}}}E{{comment: legacy}}F{{hidden_key::secret}}G{{hidden_key: lore}}H",
            ctx,
        )
        assertEquals("ABCDEFGH", commentRes.text)
        assertTrue(commentRes.localVariables.isEmpty())

        // CCv3 roll variants: N, dN, NdM±K
        val r1 = engine.evaluate("{{roll:6}}", ctx).text.toInt()
        assertTrue(r1 in 1..6)
        val r2 = engine.evaluate("{{roll:d6}}", ctx).text.toInt()
        assertTrue(r2 in 1..6)
        assertEquals("5", engine.evaluate("{{roll:d1+4}}", ctx).text)
        assertEquals("1", engine.evaluate("{{roll:2d1-1}}", ctx).text)

        // Unicode code-point safe reverse (surrogate pairs stay intact)
        assertEquals("😀bA", engine.evaluate("{{reverse:Ab😀}}", ctx).text)

        // Legacy markers <USER>, <BOT>, <CHAR>, <GROUP>, <CHARIFNOTGROUP>
        assertEquals(
            "Bob/Aria/Aria/Aria/Aria",
            engine.evaluate("<USER>/<BOT>/<CHAR>/<GROUP>/<CHARIFNOTGROUP>", MacroContext(char = "Aria", user = "Bob")).text,
        )

        // Core utilities space, newline, noop, banned, outlet, input
        assertEquals("   |\n\n||val|draft", engine.evaluate(
            "{{space::3}}|{{newline::2}}|{{noop}}{{banned::delve}}|{{outlet::k1}}|{{input}}",
            MacroContext(outlets = mapOf("k1" to "val"), input = "draft"),
        ).text)
    }

    @Test fun `env, state, and chat macros resolve all fields accurately`() {
        val engine = MacroEngine()
        val ctx = MacroContext(
            char = "Luna",
            user = "Max",
            original = "ORIG",
            description = "Desc",
            personality = "Kind",
            scenario = "Tower",
            persona = "Traveler",
            mesExamples = "FormattedEx",
            mesExamplesRaw = "RawEx",
            system = "SysPrompt",
            jailbreak = "JB",
            charPrompt = "CharSys",
            charInstruction = "CharInst",
            charDepthPrompt = "DepthNote",
            creatorNotes = "Notes",
            charVersion = "1.2.3",
            firstMessage = "Hello!",
            alternateGreetings = listOf("Alt 1", "Alt 2"),
            charAvatar = "/avatars/luna.png",
            userAvatar = "/avatars/max.png",
            group = "Luna, Sol, Nyx",
            groupNotMuted = "Luna, Sol",
            notChar = "Max, Sol",
            model = "gpt-4o",
            maxPrompt = 8192,
            maxContext = 16384,
            maxResponse = 1024,
            isMobile = true,
            lastGenerationType = "normal",
            enabledExtensions = setOf("TavernHelper", "LittleWhiteBox"),
            firstIncludedMessageId = 2,
            firstDisplayedMessageId = 1,
            messages = listOf(
                MacroMessage("hi there", isUser = true, sendDateEpochMs = Instant.parse("2024-02-05T10:04:30Z").toEpochMilli()),
                MacroMessage("system note", isUser = false, isSystem = true),
                MacroMessage("greetings", isUser = false, swipeId = 1, swipeCount = 3),
                MacroMessage("latest", isUser = true, sendDateEpochMs = Instant.parse("2024-02-05T13:04:00Z").toEpochMilli(), swipeId = 0, swipeCount = 2),
            ),
            clock = fixedClock,
        )

        assertEquals("Luna|Max|Traveler|Desc|Kind|Tower", engine.evaluate("{{char}}|{{user}}|{{persona}}|{{description}}|{{personality}}|{{scenario}}", ctx).text)
        assertEquals("FormattedEx|RawEx|SysPrompt|JB|CharSys|CharInst|DepthNote|Notes", engine.evaluate("{{mesExamples}}|{{mesExamplesRaw}}|{{system}}|{{jailbreak}}|{{charPrompt}}|{{charInstruction}}|{{charDepthPrompt}}|{{creatorNotes}}", ctx).text)
        assertEquals("Hello!|Alt 1|Alt 2|", engine.evaluate("{{greeting}}|{{greeting::1}}|{{charFirstMessage::2}}|{{greeting::9}}", ctx).text)
        assertEquals("1.2.3|1.2.3|/avatars/luna.png|/avatars/max.png", engine.evaluate("{{charVersion}}|{{char_version}}|{{char_avatar}}|{{user_avatar}}", ctx).text)
        assertEquals("Luna, Sol, Nyx|Luna, Sol|Max, Sol|gpt-4o|8192|16384|1024|true", engine.evaluate("{{group}}|{{groupNotMuted}}|{{notChar}}|{{model}}|{{maxPrompt}}|{{maxContext}}|{{maxResponse}}|{{isMobile}}", ctx).text)
        assertEquals("normal|true|false", engine.evaluate("{{lastGenerationType}}|{{hasExtension::tavernhelper}}|{{hasExtension::missing}}", ctx).text)

        // One-shot {{original}}
        assertEquals("ORIG|", engine.evaluate("{{original}}|{{original}}", ctx).text)

        // Chat macros
        assertEquals("latest|latest|greetings|3|2|1|2|1|0-3", engine.evaluate(
            "{{lastMessage}}|{{lastUserMessage}}|{{lastCharMessage}}|{{lastMessageId}}|{{firstIncludedMessageId}}|{{firstDisplayedMessageId}}|{{lastSwipeId}}|{{currentSwipeId}}|{{allChatRange}}",
            ctx,
        ).text)
    }

    @Test fun `time macros use injectable clock and support UTC offsets, datetimeformat, idle_duration, and timeDiff`() {
        val engine = MacroEngine()
        val ctx = MacroContext(
            clock = fixedClock,
            messages = listOf(
                MacroMessage("older user msg", isUser = true, sendDateEpochMs = Instant.parse("2024-02-05T10:04:30Z").toEpochMilli()),
                MacroMessage("bot reply", isUser = false, sendDateEpochMs = Instant.parse("2024-02-05T10:05:00Z").toEpochMilli()),
            ),
        )

        assertEquals("1:04 PM", engine.evaluate("{{time}}", ctx).text)
        assertEquals("3:04 PM", engine.evaluate("{{time::UTC+2}}", ctx).text)
        assertEquals("3:04 PM", engine.evaluate("{{time_UTC+2}}", ctx).text)
        assertEquals("3:04 AM", engine.evaluate("{{time_UTC-10}}", ctx).text)
        assertEquals("February 5, 2024", engine.evaluate("{{date}}", ctx).text)
        assertEquals("Monday", engine.evaluate("{{weekday}}", ctx).text)
        assertEquals("13:04", engine.evaluate("{{isotime}}", ctx).text)
        assertEquals("2024-02-05", engine.evaluate("{{isodate}}", ctx).text)
        assertEquals("2024-02-05 13:04:30 UTC", engine.evaluate("{{datetimeformat::YYYY-MM-DD HH:mm:ss [UTC]}}", ctx).text)
        assertEquals("Monday, February 5, 2024 1:04 PM", engine.evaluate("{{datetimeformat::LLLL}}", ctx).text)
        assertEquals("3 hours", engine.evaluate("{{idle_duration}}", ctx).text)
        assertEquals("3 hours ago", engine.evaluate("{{ timeDiff :: 2023-01-01 12:00:00 :: 2023-01-01 15:00:00 }}", ctx).text)
        assertEquals("in 3 hours", engine.evaluate("{{timeDiff::2023-01-01 15:00:00::2023-01-01 12:00:00}}", ctx).text)
    }

    @Test fun `variable macros, shorthands, JSON object and array paths, and xbgetvar boundary work together`() {
        val engine = MacroEngine()

        // Full local + global lifecycle
        val varRes = engine.evaluate(
            "{{setvar::hp::10}}{{incvar::hp}}/{{decvar::hp}}/{{hasvar::hp}}{{deletevar::hp}}/{{hasvar::hp}}|" +
                "{{setglobalvar::gold::5}}{{addglobalvar::gold::7}}{{getglobalvar::gold}}/{{incglobalvar::gold}}/{{decglobalvar::gold}}/{{hasglobalvar::gold}}{{deleteglobalvar::gold}}/{{hasglobalvar::gold}}|" +
                "{{var::short::ok}}{{var::short}}|{{globalvar::gshort::gok}}{{globalvar::gshort}}",
        )
        assertEquals("11/10/true/false|12/13/12/true/false|ok|gok", varRes.text)

        // JSON object/array operations and multi-level path access
        val jsonRes = engine.evaluate(
            "{{setvarkey::player::stats.hp::100}}{{setvarkey::player::items[0].name::Sword}}{{setvarkey::player::items[1].name::Shield}}" +
                "{{getvarkey::player::stats.hp}}/{{getvar::player.stats.hp}}/{{.player.items[0].name}}/{{.player.items[1].name}}" +
                "{{.player.stats.hp = 85}}/{{.player.stats.hp}}" +
                "|{{setvar::tags::[\"a\"]}}{{addvar::tags::b}}{{getvarkey::tags::1}}",
        )
        assertEquals("100/100/Sword/Shield/85|b", jsonRes.text)

        // Variable shorthand (.x / $x) operators + lazy fallback evaluation
        val shorthandRes = engine.evaluate(
            "{{.count = 10}}{{.count += 5}}{{.count -= 3}}{{.count++}}/{{.count--}}/{{.count}}|" +
                "{{.name ??= Alice}}{{.name ?? {{setvar::ran1::1}}Bob}}|{{.zero = 0}}{{.zero || fallback}}/{{.zero ?? fallback}}|" +
                "{{.truthy = hi}}{{.truthy || {{setvar::ran2::1}}nope}}|{{.count == 12}}/{{.count != 12}}/{{.count > 10}}/{{.count >= 12}}/{{.count < 20}}/{{.count <= 12}}|" +
                "{{\$g = 7}}{{\$g++}}/{{\$g}}|{{.my-var = 5}}{{.my-var--}}|{{.a++ extra}}",
        )
        assertEquals("13/12/12|AliceAlice|fallback/0|hi|true/false/true/true/true/true|8/8|4|{{.a++ extra}}", shorthandRes.text)
        assertNull(shorthandRes.localVariables["ran1"])
        assertNull(shorthandRes.localVariables["ran2"])

        // XiaobaiX xbgetvar / xbsetvar boundary must remain untouched (with nested macros inside resolved)
        val xbRes = engine.evaluate(
            "{{setvar::path::状态栏.声望.秩序}}a={{xbgetvar::{{getvar::path}}}} b={{xbsetvar::user.hp::50}} c={{xbgetvar_yaml::状态栏.roster}} d={{xbgetvar_yaml_idx::状态栏.roster}}",
        )
        assertEquals(
            "a={{xbgetvar::状态栏.声望.秩序}} b={{xbsetvar::user.hp::50}} c={{xbgetvar_yaml::状态栏.roster}} d={{xbgetvar_yaml_idx::状态栏.roster}}",
            xbRes.text,
        )
    }

    @Test fun `registry extensibility, dynamic macros, validation, and DoS guards hold`() {
        // Custom registry copy does not mutate default registry
        val customRegistry = MacroRegistry.createDefault().copy()
        customRegistry.registerMacro(
            name = "strict-int",
            unnamedArgs = listOf(MacroArgDef("n", types = setOf(MacroValueType.INTEGER))),
            strictArgs = true,
            handler = { ctx -> "#${ctx.unnamedArgs[0]}#" },
        )
        customRegistry.registerMacro(
            name = "loose-int",
            unnamedArgs = listOf(MacroArgDef("n", types = setOf(MacroValueType.INTEGER))),
            strictArgs = false,
            handler = { ctx -> "#${ctx.unnamedArgs[0]}#" },
        )
        customRegistry.registerMacro(name = "self-recurse", handler = { ctx -> ctx.resolve("{{self-recurse}}") })
        customRegistry.registerMacro(name = "custom-flag", handler = { "yes" })

        val customEngine = MacroEngine(customRegistry)
        assertEquals("#42#", customEngine.evaluate("{{strict-int::42}}").text)
        assertEquals("{{strict-int::abc}}", customEngine.evaluate("{{strict-int::abc}}").text)
        assertEquals("#abc#", customEngine.evaluate("{{loose-int::abc}}").text)
        assertEquals("{{char::extra}}", customEngine.evaluate("{{char::extra}}", MacroContext(char = "A")).text)
        assertEquals("{{reverse}}", customEngine.evaluate("{{reverse}}").text)
        assertEquals("{{reverse::a::b}}", customEngine.evaluate("{{reverse::a::b}}").text)
        assertEquals("OK", customEngine.evaluate("{{if custom-flag}}OK{{/if}}").text)

        // Default engine doesn't see customRegistry's macros
        assertEquals("{{strict-int::42}}", MacroEngine().evaluate("{{strict-int::42}}").text)

        // Dynamic macro override per call + resolve() convenience API
        val dynCtx = MacroContext(
            char = "DefaultChar",
            dynamicMacros = mapOf(
                "char" to MacroDynamicValue.Text("OverrideChar"),
                "dynFlag" to MacroDynamicValue.Handler { "true" },
            ),
        )
        assertEquals("OverrideChar|yes", customEngine.evaluate("{{char}}|{{if dynFlag}}yes{{/if}}", dynCtx).text)
        assertEquals("OverrideChar", customEngine.resolve("char", dynCtx))

        // Recursion guard (MAX_NESTING = 64) stops both self-recursion and 80-deep nesting without throwing
        assertEquals("{{self-recurse}}", customEngine.evaluate("{{self-recurse}}").text)
        val deepNested = "{{reverse::".repeat(80) + "x" + "}}".repeat(80)
        val deepOutput = customEngine.evaluate(deepNested).text
        assertTrue(deepOutput.isNotEmpty())

        // Roll DoS cap (1000 max dice), invalid roll formulas, and array index DoS guard
        assertEquals("1000", customEngine.evaluate("{{roll::999999d1}}").text)
        assertEquals("", customEngine.evaluate("{{roll::1d0}}").text)
        assertEquals("", customEngine.evaluate("{{roll::notadice}}").text)
        val hugeIdxRes = customEngine.evaluate("{{setvarkey::arr::9999999::boom}}{{getvar::arr}}")
        assertEquals("", hugeIdxRes.text)
    }

    @Test fun `pick inside different scoped blocks uses distinct global offsets`() {
        val engine = MacroEngine()
        val ctx = MacroContext(chatSeed = "scoped-pick-seed")
        val options = (1..20).joinToString("::") { "opt$it" }
        val template = "{{setvar::a}}{{pick::$options}}{{/setvar}}{{setvar::b}}{{pick::$options}}{{/setvar}}{{.a}}|{{.b}}"
        val first = engine.evaluate(template, ctx).text
        val second = engine.evaluate(template, ctx).text
        assertEquals(first, second)
        val (a, b) = first.split("|")
        assertFalse(a == b, "two identical {{pick}} macros in different scoped blocks should have distinct global offsets: $first")
    }
}
