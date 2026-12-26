package com.stmini.core.engine.parity

import com.stmini.core.engine.macro.ArgSeparatorKind
import com.stmini.core.engine.macro.MacroAliasDef
import com.stmini.core.engine.macro.MacroArgDef
import com.stmini.core.engine.macro.MacroCategory
import com.stmini.core.engine.macro.MacroContext
import com.stmini.core.engine.macro.MacroDefinition
import com.stmini.core.engine.macro.MacroDynamicValue
import com.stmini.core.engine.macro.MacroEngine
import com.stmini.core.engine.macro.MacroEnvBuilder
import com.stmini.core.engine.macro.MacroEnvProviderOrder
import com.stmini.core.engine.macro.MacroLexer
import com.stmini.core.engine.macro.MacroListSpec
import com.stmini.core.engine.macro.MacroMessage
import com.stmini.core.engine.macro.MacroParser
import com.stmini.core.engine.macro.MacroRegistry
import com.stmini.core.engine.macro.MacroCallNode
import com.stmini.core.engine.macro.VariableExprNode
import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Batch 6 P0-09: upstream SillyTavern Macro 2.0 test translations plus Golden Fixture differential assertions.
 * All vectors are self-contained in /golden/upstream_parity_golden.json and derived from upstream tests/frontend.
 */
class Batch6UpstreamMacroDifferentialTest {
    private val golden: JsonObject by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/golden/upstream_parity_golden.json")) {
            "Missing golden fixture /golden/upstream_parity_golden.json"
        }
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        Json.parseToJsonElement(text).jsonObject
    }
    private val macroGolden: JsonObject get() = golden.getValue("macro").jsonObject

    private fun jsonString(element: JsonObject, key: String): String? =
        element[key]?.let { if (it is JsonPrimitive) it.content else null }

    @Test
    fun `upstream MacroEngine golden vectors evaluate identically`() {
        val engine = MacroEngine()
        val context = MacroContext(user = "User", char = "Character")
        val vectors = macroGolden.getValue("engineVectors").jsonArray
        assertTrue(vectors.size >= 100, "expected broad upstream macro engine vector set")
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = jsonString(vector, "name").orEmpty()
            val input = jsonString(vector, "input").orEmpty()
            val expected = jsonString(vector, "expected").orEmpty()
            val actual = engine.evaluate(input, context).text
            if (actual != expected) failures += "$name: input=${quote(input)} expected=${quote(expected)} actual=${quote(actual)}"
        }
        assertTrue(failures.isEmpty(), "MacroEngine upstream differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream variable shorthand golden vectors evaluate identically`() {
        val engine = MacroEngine()
        val context = MacroContext(user = "User", char = "Character")
        val vectors = macroGolden.getValue("variableShorthandVectors").jsonArray
        assertTrue(vectors.size >= 80, "expected broad upstream variable shorthand vector set")
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = jsonString(vector, "name").orEmpty()
            val input = jsonString(vector, "input").orEmpty()
            val expected = jsonString(vector, "expected").orEmpty()
            val local = vector["local"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val global = vector["global"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val actual = engine.evaluate(input, context, localVariables = local, globalVariables = global).text
            if (actual != expected) failures += "$name: input=${quote(input)} expected=${quote(expected)} actual=${quote(actual)}"
        }
        assertTrue(failures.isEmpty(), "Variable shorthand upstream differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream time chat and roll macro golden vectors evaluate identically`() {
        val engine = MacroEngine()
        val failures = mutableListOf<String>()
        for (raw in macroGolden.getValue("timeVectors").jsonArray) {
            val vector = raw.jsonObject
            val clock = Clock.fixed(Instant.parse(jsonString(vector, "clock")!!), ZoneId.of(jsonString(vector, "zone") ?: "UTC"))
            val messages = (vector["messages"] as? JsonArray)?.map { messageElement ->
                val message = messageElement.jsonObject
                MacroMessage(
                    text = jsonString(message, "text").orEmpty(),
                    isUser = message["isUser"]?.jsonPrimitive?.booleanOrNull ?: false,
                    isSystem = message["isSystem"]?.jsonPrimitive?.booleanOrNull ?: false,
                    sendDateEpochMs = (message["sendDateEpochMs"] as? JsonPrimitive)?.longOrNull,
                )
            }.orEmpty()
            val actual = engine.evaluate(jsonString(vector, "input").orEmpty(), MacroContext(clock = clock, messages = messages)).text
            val expected = jsonString(vector, "expected").orEmpty()
            if (actual != expected) failures += "${jsonString(vector, "name")}: expected=${quote(expected)} actual=${quote(actual)}"
        }
        for (raw in macroGolden.getValue("chatVectors").jsonArray) {
            val vector = raw.jsonObject
            val messages = vector.getValue("messages").jsonArray.map { element ->
                val message = element.jsonObject
                MacroMessage(
                    text = jsonString(message, "text").orEmpty(),
                    isUser = message["isUser"]?.jsonPrimitive?.booleanOrNull ?: false,
                    isSystem = message["isSystem"]?.jsonPrimitive?.booleanOrNull ?: false,
                    swipeId = (message["swipeId"] as? JsonPrimitive)?.intOrNull,
                    swipeCount = (message["swipeCount"] as? JsonPrimitive)?.intOrNull,
                )
            }
            val actual = engine.evaluate(jsonString(vector, "input").orEmpty(), MacroContext(messages = messages)).text
            val expected = jsonString(vector, "expected").orEmpty()
            if (actual != expected) failures += "${jsonString(vector, "name")}: expected=${quote(expected)} actual=${quote(actual)}"
        }
        for (raw in macroGolden.getValue("rollVectors").jsonArray) {
            val vector = raw.jsonObject
            val seed = vector["seed"]?.jsonPrimitive?.intOrNull ?: 42
            val chatSeed = jsonString(vector, "chatSeed").orEmpty()
            val actual = engine.evaluate(
                jsonString(vector, "input").orEmpty(),
                MacroContext(random = Random(seed), chatSeed = chatSeed, user = "User", char = "Character"),
            ).text
            val expected = jsonString(vector, "expected").orEmpty()
            if (actual != expected) failures += "${jsonString(vector, "name")}: expected=${quote(expected)} actual=${quote(actual)}"
        }
        assertTrue(failures.isEmpty(), "Time/chat/roll golden failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream environment state and chat macro vector resolves all fields`() {
        val engine = MacroEngine()
        val vectors = macroGolden.getValue("environmentVectors").jsonArray
        val vector = vectors.single().jsonObject
        val clock = Clock.fixed(Instant.parse("2024-02-05T13:04:30Z"), ZoneOffset.UTC)
        val context = MacroContext(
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
            input = "draft",
            isMobile = true,
            lastGenerationType = "normal",
            enabledExtensions = setOf("TavernHelper", "LittleWhiteBox"),
            outlets = mapOf("hud" to "HUD-Text"),
            clock = clock,
        )
        val actual = engine.evaluate(jsonString(vector, "input")!!, context).text
        assertEquals(jsonString(vector, "expected"), actual)
    }

    @Test
    fun `upstream MacroLexer golden token streams match type and image`() {
        val vectors = macroGolden.getValue("lexerVectors").jsonArray
        assertTrue(vectors.size >= 14)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val input = jsonString(vector, "input").orEmpty()
            val result = MacroLexer.tokenize(input)
            val expectedTokens = vector.getValue("tokens").jsonArray.map { token ->
                val pair = token.jsonArray
                pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content
            }
            val actualTokens = result.tokens.map { it.type.name to it.image }
            if (actualTokens != expectedTokens) {
                failures += "${jsonString(vector, "name")}: input=${quote(input)} expected=$expectedTokens actual=$actualTokens"
            }
        }
        assertTrue(failures.isEmpty(), "MacroLexer differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `MacroParser builds AST for arguments flags scopes and variable expressions`() {
        val simple = MacroParser.parseDocument("{{user}}").items.single() as MacroCallNode
        assertEquals("user", simple.name)
        assertEquals(ArgSeparatorKind.NONE, simple.separatorKind)
        assertTrue(simple.arguments.isEmpty())
        assertTrue(simple.isComplete)

        val doubleColon = MacroParser.parseDocument("{{reverse::abc}}").items.single() as MacroCallNode
        assertEquals("reverse", doubleColon.name)
        assertEquals(ArgSeparatorKind.DOUBLE_COLON, doubleColon.separatorKind)
        assertEquals(1, doubleColon.arguments.size)
        assertFalse(doubleColon.arguments.single().hasNestedMacros)

        val singleColon = MacroParser.parseDocument("{{reverse:abc}}").items.single() as MacroCallNode
        assertEquals(ArgSeparatorKind.COLON, singleColon.separatorKind)
        assertEquals(1, singleColon.arguments.size)

        val equalsSep = MacroParser.parseDocument("{{reverse=abc}}").items.single() as MacroCallNode
        assertEquals(ArgSeparatorKind.EQUALS, equalsSep.separatorKind)
        assertEquals(1, equalsSep.arguments.size)

        val whitespaceSep = MacroParser.parseDocument("{{reverse abc def}}").items.single() as MacroCallNode
        assertEquals(ArgSeparatorKind.WHITESPACE, whitespaceSep.separatorKind)
        assertEquals(1, whitespaceSep.arguments.size)

        val nested = MacroParser.parseDocument("{{reverse::{{char}}}}").items.single() as MacroCallNode
        assertTrue(nested.arguments.single().hasNestedMacros)

        val flagged = MacroParser.parseDocument("{{ ! ? > flag-probe }}").items.single() as MacroCallNode
        assertEquals("flag-probe", flagged.name)
        assertTrue(flagged.flags.immediate)
        assertTrue(flagged.flags.delayed)
        assertTrue(flagged.flags.filter)
        assertFalse(flagged.flags.closingBlock)

        val scopedDocument = MacroParser.parseDocument("{{if true}}A{{else}}B{{/if}}")
        val scopedIf = scopedDocument.items.first() as MacroCallNode
        assertEquals("if", scopedIf.name)
        assertTrue(scopedDocument.items.any { it is MacroCallNode && it.name == "if" })
        assertEquals("A", MacroEngine().evaluate("{{if true}}A{{else}}B{{/if}}").text)

        val variable = MacroParser.parseDocument("{{.x = 5}}").items.single() as VariableExprNode
        assertFalse(variable.isGlobal)
        assertEquals("x", variable.varName)
        assertEquals("=", variable.operator)
        assertFalse(variable.hasNestedMacros)

        val globalInc = MacroParser.parseDocument("{{" + "$" + "counter++}}").items.single() as VariableExprNode
        assertTrue(globalInc.isGlobal)
        assertEquals("counter", globalInc.varName)
        assertEquals("++", globalInc.operator)

        // Recovery: incomplete outer macro flattens while complete nested macro remains resolvable.
        val recovered = MacroEngine().evaluate("Test {{ hehe {{user}}", MacroContext(user = "User"))
        assertEquals("Test {{ hehe User", recovered.text)
        val incomplete = MacroParser.parseDocument("Test {{ hehe {{user}}")
        assertTrue(incomplete.items.isNotEmpty())
        assertEquals("User", MacroEngine().evaluate("{{user}}", MacroContext(user = "User")).text)
    }

    @Test
    fun `upstream MacroRegistry registration validation and aliases`() {
        val registry = MacroRegistry()
        val valid = registry.registerMacro(
            name = "test-valid",
            unnamedArgs = listOf(MacroArgDef("a"), MacroArgDef("b")),
            list = MacroListSpec(min = 1, max = 3),
            strictArgs = false,
            description = "Test macro for validation.",
            handler = { ctx -> ctx.args.joinToString(",") },
        )
        assertEquals("test-valid", valid.name)
        assertEquals(2, valid.minArgs)
        assertEquals(2, valid.maxArgs)
        assertEquals(1, valid.list?.min)
        assertEquals(3, valid.list?.max)
        assertFalse(valid.strictArgs)
        assertEquals("Test macro for validation.", valid.description)

        assertThrows(IllegalArgumentException::class.java) { registry.registerMacro("   ") { "" } }
        assertThrows(IllegalArgumentException::class.java) { MacroRegistry().registerMacro("bad-name", unnamedArgs = listOf(MacroArgDef("opt", optional = true), MacroArgDef("req"))) { "" } }
        assertThrows(IllegalArgumentException::class.java) { MacroRegistry().registerMacro("bad-list-min", list = MacroListSpec(min = -1)) { "" } }
        assertThrows(IllegalArgumentException::class.java) { MacroRegistry().registerMacro("bad-list-max", list = MacroListSpec(min = 2, max = 1)) { "" } }
        assertThrows(IllegalArgumentException::class.java) { registry.registerMacro("validMacro", aliases = listOf(MacroAliasDef("validMacro"))) { "" } }

        for (accepted in listOf("validMacro", "macro-with-hyphen", "legacy_macro", "my2cents", "a")) {
            assertTrue(MacroRegistry.isIdentifierValid(accepted), "expected valid identifier: $accepted")
        }
        for (rejected in listOf("", "   ", "1digit", "-hyphen", "with space", "bad!char", "a.b")) {
            assertFalse(MacroRegistry.isIdentifierValid(rejected), "expected invalid identifier: $rejected")
        }

        registry.registerMacro("alias-target") { _ -> "target-result" }
        assertTrue(registry.registerMacroAlias("alias-target", "my-alias"))
        val alias = registry.getMacro("my-alias")!!
        assertEquals("my-alias", alias.name)
        assertEquals("alias-target", alias.aliasOf)
        assertEquals(true, alias.aliasVisible)
        assertEquals("alias-target", registry.getPrimaryMacro("my-alias")?.name)
        assertEquals("target-result", MacroEngine(registry).evaluate("{{my-alias}}").text)

        assertTrue(registry.registerMacroAlias("alias-target", "hidden-alias", visible = false))
        assertEquals(false, registry.getMacro("hidden-alias")?.aliasVisible)
        assertTrue(registry.getAllMacros().any { it.name == "hidden-alias" })
        assertTrue(registry.getAllMacros(excludeHiddenAliases = true).none { it.name == "hidden-alias" })
        assertTrue(registry.getAllMacros(excludeAliases = true).none { it.aliasOf != null })

        assertTrue(registry.registerMacroAlias("my-alias", "second-alias"))
        assertEquals("alias-target", registry.getMacro("second-alias")?.aliasOf)
        assertFalse(registry.registerMacroAlias("alias-target", "ALIAS-TARGET"))
        assertFalse(registry.registerMacroAlias("missing-target", "orphan-alias"))
        assertFalse(registry.registerMacroAlias("alias-target", "bad alias"))
        assertFalse(registry.registerMacroAlias("alias-target", "-bad"))

        registry.registerMacro("case-target") { _ -> "case" }
        assertTrue(registry.registerMacroAlias("case-target", "CaseAlias"))
        assertEquals("case-target", registry.getMacro("casealias")?.aliasOf)
        assertEquals("case-target", registry.getMacro("CASEALIAS")?.aliasOf)
    }

    @Test
    fun `upstream MacroEnvBuilder names original dynamic macros and provider order`() {
        val overrides = MacroEnvBuilder().build(
            content = "ignored",
            context = MacroContext(user = "UserOverride", char = "CharOverride"),
            localVariables = mutableMapOf(),
            globalVariables = mutableMapOf(),
        )
        assertEquals("UserOverride", overrides.names.user)
        assertEquals("CharOverride", overrides.names.char)

        val group = MacroEnvBuilder().build(
            content = "",
            context = MacroContext(user = "UserSolo", char = "CharSolo"),
            localVariables = mutableMapOf(),
            globalVariables = mutableMapOf(),
        )
        assertEquals("CharSolo", group.names.group)
        assertEquals("CharSolo", group.names.groupNotMuted)
        assertEquals("UserSolo", group.names.notChar)

        val groupChat = MacroEnvBuilder().build(
            content = "",
            context = MacroContext(user = "User", char = "Char", group = "Group One, Group Two", notChar = "Group One, Group Two"),
            localVariables = mutableMapOf(),
            globalVariables = mutableMapOf(),
        )
        assertEquals("Group One, Group Two", groupChat.names.group)
        assertEquals("Group One, Group Two", groupChat.names.groupNotMuted)
        assertEquals("Group One, Group Two", groupChat.names.notChar)

        val originalEnv = MacroEnvBuilder().build(
            content = "",
            context = MacroContext(original = "ORIGINAL_VALUE"),
            localVariables = mutableMapOf(),
            globalVariables = mutableMapOf(),
        )
        assertEquals("ORIGINAL_VALUE", originalEnv.consumeOriginal())
        assertEquals("", originalEnv.consumeOriginal())
        assertEquals("ORIGINAL_VALUE|", MacroEngine().evaluate("{{original}}|{{original}}", MacroContext(original = "ORIGINAL_VALUE")).text)

        val dynamicContext = MacroContext(
            user = "User",
            char = "Character",
            dynamicMacros = mapOf(
                "MyMacro" to MacroDynamicValue.Text("value1"),
                "UPPERCASE" to MacroDynamicValue.Text("value2"),
                "number" to MacroDynamicValue.Text("42"),
                "handler" to MacroDynamicValue.Handler { "handled" },
                "defined" to MacroDynamicValue.Definition(MacroDefinition(name = "defined", handler = { "defined-result" })),
            ),
        )
        val dynamicEnv = MacroEnvBuilder().build("", dynamicContext, mutableMapOf(), mutableMapOf())
        assertTrue("mymacro" in dynamicEnv.dynamicMacros)
        assertTrue("uppercase" in dynamicEnv.dynamicMacros)
        assertFalse("MyMacro" in dynamicEnv.dynamicMacros)
        val dynamicEngine = MacroEngine()
        assertEquals(
            "value1|value2|42|handled|defined-result",
            dynamicEngine.evaluate("{{mymacro}}|{{uppercase}}|{{number}}|{{handler}}|{{defined}}", dynamicContext).text,
        )

        val builder = MacroEnvBuilder()
        builder.registerProvider(MacroEnvProviderOrder.LATEST) { env, _ -> env.extra["order"] = (env.extra["order"] as? String).orEmpty() + "100" }
        builder.registerProvider(MacroEnvProviderOrder.EARLY) { env, _ -> env.extra["order"] = (env.extra["order"] as? String).orEmpty() + "10" }
        builder.registerProvider(MacroEnvProviderOrder.NORMAL) { env, _ ->
            env.extra["order"] = (env.extra["order"] as? String).orEmpty() + "50"
            throw IllegalStateException("provider failure must not break env construction")
        }
        builder.registerProvider(MacroEnvProviderOrder.EARLIEST) { env, _ -> env.extra["order"] = (env.extra["order"] as? String).orEmpty() + "0" }
        builder.registerProvider(MacroEnvProviderOrder.LATE) { env, _ -> env.extra["order"] = (env.extra["order"] as? String).orEmpty() + "90" }
        val ordered = builder.build("", MacroContext(), mutableMapOf(), mutableMapOf())
        assertEquals("0105090100", ordered.extra["order"])
    }

    @Test
    fun `upstream engine pre and post processors run in priority order and receive env`() {
        val preEngine = MacroEngine()
        preEngine.addPreProcessor(priority = 50, source = "test") { text, _ -> text.replace("[[USER]]", "TestUser") }
        assertEquals("Hello TestUser!", preEngine.evaluate("Hello [[USER]]!", MacroContext()).text)
        val postEngine = MacroEngine()
        postEngine.addPostProcessor(priority = 50, source = "test") { text, _ -> "[$text]" }
        assertEquals("[Hello User!]", postEngine.evaluate("Hello {{user}}!", MacroContext(user = "User")).text)

        val preOrdered = MacroEngine()
        preOrdered.addPreProcessor(priority = 20) { text, _ -> text + "B" }
        preOrdered.addPreProcessor(priority = 10) { text, _ -> text + "A" }
        assertEquals("XAB", preOrdered.evaluate("X").text)
        val postOrdered = MacroEngine()
        postOrdered.addPostProcessor(priority = 10) { text, _ -> "[$text]" }
        postOrdered.addPostProcessor(priority = 20) { text, _ -> "($text)" }
        assertEquals("([X])", postOrdered.evaluate("X").text)

        val envPre = MacroEngine()
        envPre.addPreProcessor { text, env -> text.replace("__NAME__", env.names.user) }
        assertEquals("Hello EnvUser!", envPre.evaluate("Hello __NAME__!", MacroContext(user = "EnvUser")).text)
        val envPost = MacroEngine()
        envPost.addPostProcessor { text, env -> "$text (by ${env.names.char})" }
        assertEquals("Message (by EnvChar)", envPost.evaluate("Message", MacroContext(char = "EnvChar")).text)
    }

    private fun quote(value: String): String = JsonPrimitive(value).toString()
}
