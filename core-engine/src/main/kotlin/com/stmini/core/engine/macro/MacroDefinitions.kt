package com.stmini.core.engine.macro

import kotlin.random.Random

/**
 * Registers all built-in SillyTavern Macro 2.0 + CCv3 CBS macro definition groups
 * (core, env, state, chat, time, variable) into a [MacroRegistry].
 */
object MacroDefinitions {
    const val ELSE_MARKER: String = "\u0000\u001FELSE\u001F\u0000"
    const val DEFAULT_CHAR_AVATAR_PATH: String = "/avatar/char"
    const val DEFAULT_USER_AVATAR_PATH: String = "/avatar/user"
    private const val MAX_ROLL_COUNT: Int = 1000
    private const val MAX_REPEAT_COUNT: Int = 1000

    private val DIGITS_ONLY_REGEX = Regex("""^\d+$""")
    private val ROLL_FORMULA_REGEX = Regex("""^(\d*)[dD](\d+)(?:\s*([+-])\s*(\d+))?$""")
    private val LEADING_BANG_REGEX = Regex("""^\s*!\s*""")
    private val VAR_SHORTHAND_CONDITION_REGEX = Regex("""^([.$])([a-zA-Z_](?:[\w-]*[\w])?(?:\.[a-zA-Z0-9_](?:[\w-]*[\w])?|\[\d+\])*)$""")

    fun registerAllBuiltins(registry: MacroRegistry) {
        registerCoreMacros(registry)
        registerEnvMacros(registry)
        registerStateMacros(registry)
        registerChatMacros(registry)
        registerTimeMacros(registry)
        registerVariableMacros(registry)
    }

    fun registerCoreMacros(registry: MacroRegistry) {
        registry.registerMacro(
            name = "space",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(
                MacroArgDef("count", optional = true, defaultValue = "1", types = setOf(MacroValueType.INTEGER)),
            ),
            description = "Returns one or more spaces.",
            handler = { ctx ->
                val count = (ctx.unnamedArgs.firstOrNull()?.trim()?.toIntOrNull() ?: 1).coerceIn(0, MAX_REPEAT_COUNT)
                " ".repeat(count)
            },
        )

        registry.registerMacro(
            name = "newline",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(
                MacroArgDef("count", optional = true, defaultValue = "1", types = setOf(MacroValueType.INTEGER)),
            ),
            description = "Inserts one or more newlines.",
            handler = { ctx ->
                val count = (ctx.unnamedArgs.firstOrNull()?.trim()?.toIntOrNull() ?: 1).coerceIn(0, MAX_REPEAT_COUNT)
                "\n".repeat(count)
            },
        )

        registry.registerMacro(
            name = "noop",
            category = MacroCategory.UTILITY,
            description = "Produces an empty string.",
            handler = { "" },
        )

        registry.registerMacro(
            name = "trim",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(MacroArgDef("content", optional = true)),
            description = "Non-scoped: trims surrounding newlines in post-processing. Scoped: returns auto-trimmed content.",
            handler = { ctx ->
                if (ctx.isScoped) ctx.unnamedArgs.firstOrNull().orEmpty() else "{{trim}}"
            },
        )

        registry.registerMacro(
            name = "//",
            aliases = listOf(
                MacroAliasDef("comment", visible = false),
                MacroAliasDef("hidden_key", visible = false),
            ),
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(MacroArgDef("comment", optional = true)),
            strictArgs = false,
            delayArgResolution = true,
            description = "Comment / CCv3 hidden_key macro that produces an empty string without evaluating its body.",
            handler = { "" },
        )

        registry.registerMacro(
            name = "reverse",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(MacroArgDef("value")),
            description = "Reverses the characters (Unicode code points) of the provided argument.",
            handler = { ctx -> reverseCodePoints(ctx.unnamedArgs.firstOrNull().orEmpty()) },
        )

        registry.registerMacro(
            name = "random",
            category = MacroCategory.RANDOM,
            list = MacroListSpec(min = 0, max = null),
            description = "Picks a random item from a list.",
            handler = { ctx ->
                val items = parseRandomList(ctx.list.orEmpty())
                if (items.isEmpty()) "" else items[ctx.env.context.random.nextInt(items.size)]
            },
        )

        registry.registerMacro(
            name = "pick",
            category = MacroCategory.RANDOM,
            list = MacroListSpec(min = 0, max = null),
            description = "Deterministically picks an item from a list based on chat seed, content, and macro offset.",
            handler = { ctx ->
                val items = parseRandomList(ctx.list.orEmpty())
                if (items.isEmpty()) "" else {
                    val effectiveOffset = ctx.env.context.macroOffset + ctx.globalOffset
                    val idx = stableIndex(
                        chatSeed = ctx.env.context.chatSeed,
                        rawContent = ctx.env.content,
                        macroOffset = effectiveOffset,
                        rerollSeed = ctx.env.state.pickRerollSeed,
                        size = items.size,
                    )
                    items[idx]
                }
            },
        )

        registry.registerMacro(
            name = "roll",
            category = MacroCategory.RANDOM,
            unnamedArgs = listOf(MacroArgDef("formula")),
            returnTypes = setOf(MacroValueType.INTEGER),
            description = "Rolls dice using NdM±K, dM, or N syntax.",
            handler = { ctx -> rollDice(ctx.unnamedArgs.firstOrNull().orEmpty(), ctx.env.context.random) },
        )

        registry.registerMacro(
            name = "if",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(
                MacroArgDef("condition"),
                MacroArgDef("content"),
            ),
            delayArgResolution = true,
            description = "Conditional macro with delayed branch evaluation and optional {{else}}.",
            handler = { ctx -> evaluateIfMacro(ctx) },
        )

        registry.registerMacro(
            name = "else",
            category = MacroCategory.UTILITY,
            description = "Marks the else branch inside a scoped {{if}} block.",
            handler = { ELSE_MARKER },
        )

        registry.registerMacro(
            name = "banned",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(MacroArgDef("word", optional = true)),
            strictArgs = false,
            description = "Legacy banned word directive (no-op for chat completions).",
            handler = { "" },
        )

        registry.registerMacro(
            name = "outlet",
            category = MacroCategory.UTILITY,
            unnamedArgs = listOf(MacroArgDef("key")),
            description = "Returns the world info outlet prompt for the given key.",
            handler = { ctx ->
                val key = ctx.unnamedArgs.firstOrNull()?.trim().orEmpty()
                if (key.isEmpty()) "" else ctx.env.state.outlets[key].orEmpty()
            },
        )

        registry.registerMacro(
            name = "input",
            category = MacroCategory.UTILITY,
            description = "Current text from the chat input box.",
            handler = { ctx -> ctx.env.system.input },
        )
    }

    fun registerEnvMacros(registry: MacroRegistry) {
        registry.registerMacro("user", category = MacroCategory.NAMES, handler = { it.env.names.user })
        registry.registerMacro("char", category = MacroCategory.NAMES, handler = { it.env.names.char })
        registry.registerMacro(
            name = "group",
            aliases = listOf(MacroAliasDef("charIfNotGroup", visible = false)),
            category = MacroCategory.NAMES,
            handler = { it.env.names.group },
        )
        registry.registerMacro("groupNotMuted", category = MacroCategory.NAMES, handler = { it.env.names.groupNotMuted })
        registry.registerMacro("notChar", category = MacroCategory.NAMES, handler = { it.env.names.notChar })

        registry.registerMacro("charPrompt", category = MacroCategory.CHARACTER, handler = { it.env.character.charPrompt })
        registry.registerMacro("charInstruction", category = MacroCategory.CHARACTER, handler = { it.env.character.charInstruction })
        registry.registerMacro(
            name = "charDescription",
            aliases = listOf(MacroAliasDef("description")),
            category = MacroCategory.CHARACTER,
            handler = { it.env.character.description },
        )
        registry.registerMacro(
            name = "charPersonality",
            aliases = listOf(MacroAliasDef("personality")),
            category = MacroCategory.CHARACTER,
            handler = { it.env.character.personality },
        )
        registry.registerMacro(
            name = "charScenario",
            aliases = listOf(MacroAliasDef("scenario")),
            category = MacroCategory.CHARACTER,
            handler = { it.env.character.scenario },
        )
        registry.registerMacro("persona", category = MacroCategory.CHARACTER, handler = { it.env.character.persona })
        registry.registerMacro("mesExamples", category = MacroCategory.CHARACTER, handler = { it.env.character.mesExamples })
        registry.registerMacro("mesExamplesRaw", category = MacroCategory.CHARACTER, handler = { it.env.character.mesExamplesRaw })
        registry.registerMacro("charDepthPrompt", category = MacroCategory.CHARACTER, handler = { it.env.character.charDepthPrompt })
        registry.registerMacro(
            name = "charCreatorNotes",
            aliases = listOf(MacroAliasDef("creatorNotes")),
            category = MacroCategory.CHARACTER,
            handler = { it.env.character.creatorNotes },
        )
        registry.registerMacro(
            name = "charFirstMessage",
            aliases = listOf(MacroAliasDef("greeting")),
            category = MacroCategory.CHARACTER,
            unnamedArgs = listOf(
                MacroArgDef("index", optional = true, defaultValue = "0", types = setOf(MacroValueType.INTEGER)),
            ),
            handler = { ctx ->
                val index = ctx.unnamedArgs.firstOrNull()?.trim()?.toIntOrNull() ?: 0
                if (index == 0) ctx.env.character.firstMessage
                else if (index > 0) ctx.env.character.alternateGreetings.getOrNull(index - 1).orEmpty()
                else ""
            },
        )
        registry.registerMacro(
            name = "charVersion",
            aliases = listOf(
                MacroAliasDef("version", visible = false),
                MacroAliasDef("char_version", visible = false),
            ),
            category = MacroCategory.CHARACTER,
            handler = { it.env.character.version },
        )
        registry.registerMacro(
            name = "char_avatar",
            aliases = listOf(MacroAliasDef("charAvatar", visible = false)),
            category = MacroCategory.CHARACTER,
            description = "Character avatar path; falls back to the local virtual route /avatar/char.",
            handler = { it.env.character.charAvatar.ifBlank { DEFAULT_CHAR_AVATAR_PATH } },
        )
        registry.registerMacro(
            name = "user_avatar",
            aliases = listOf(MacroAliasDef("userAvatar", visible = false)),
            category = MacroCategory.CHARACTER,
            description = "User persona avatar path; falls back to the local virtual route /avatar/user.",
            handler = { it.env.character.userAvatar.ifBlank { DEFAULT_USER_AVATAR_PATH } },
        )

        registry.registerMacro(
            name = "system",
            aliases = listOf(
                MacroAliasDef("systemPrompt"),
                MacroAliasDef("defaultSystemPrompt", visible = false),
            ),
            category = MacroCategory.PROMPTS,
            handler = { it.env.system.systemPrompt },
        )
        registry.registerMacro("jailbreak", category = MacroCategory.PROMPTS, handler = { it.env.system.jailbreak })

        registry.registerMacro("model", category = MacroCategory.STATE, handler = { it.env.system.model })
        registry.registerMacro(
            name = "maxPrompt",
            aliases = listOf(MacroAliasDef("maxPromptTokens")),
            category = MacroCategory.STATE,
            returnTypes = setOf(MacroValueType.INTEGER),
            handler = { it.env.system.maxPrompt.toString() },
        )
        registry.registerMacro(
            name = "maxContext",
            aliases = listOf(MacroAliasDef("maxContextTokens")),
            category = MacroCategory.STATE,
            returnTypes = setOf(MacroValueType.INTEGER),
            handler = { it.env.system.maxContext.toString() },
        )
        registry.registerMacro(
            name = "maxResponse",
            aliases = listOf(MacroAliasDef("maxResponseTokens")),
            category = MacroCategory.STATE,
            returnTypes = setOf(MacroValueType.INTEGER),
            handler = { it.env.system.maxResponse.toString() },
        )
        registry.registerMacro(
            name = "original",
            category = MacroCategory.CHARACTER,
            handler = { it.env.consumeOriginal() },
        )
        registry.registerMacro(
            name = "isMobile",
            category = MacroCategory.STATE,
            returnTypes = setOf(MacroValueType.BOOLEAN),
            handler = { it.env.system.isMobile.toString() },
        )
    }

    fun registerStateMacros(registry: MacroRegistry) {
        registry.registerMacro(
            name = "lastGenerationType",
            category = MacroCategory.STATE,
            handler = { it.env.state.lastGenerationType },
        )
        registry.registerMacro(
            name = "hasExtension",
            category = MacroCategory.STATE,
            unnamedArgs = listOf(MacroArgDef("extensionName")),
            returnTypes = setOf(MacroValueType.BOOLEAN),
            handler = { ctx ->
                val target = ctx.unnamedArgs.firstOrNull()?.trim().orEmpty()
                val enabled = target.isNotEmpty() && ctx.env.state.enabledExtensions.any { it.equals(target, ignoreCase = true) }
                enabled.toString()
            },
        )
    }

    fun registerChatMacros(registry: MacroRegistry) {
        registry.registerMacro("lastMessage", category = MacroCategory.CHAT) { ctx ->
            val messages = ctx.env.context.messages
            val idx = findLastMessageIndex(messages)
            if (idx != null) messages[idx].text else ""
        }
        registry.registerMacro("lastMessageId", category = MacroCategory.CHAT, returnTypes = setOf(MacroValueType.INTEGER)) { ctx ->
            findLastMessageIndex(ctx.env.context.messages)?.toString().orEmpty()
        }
        registry.registerMacro("lastUserMessage", category = MacroCategory.CHAT) { ctx ->
            val messages = ctx.env.context.messages
            val idx = findLastMessageIndex(messages) { it.isUser && !it.isSystem }
            if (idx != null) messages[idx].text else ""
        }
        registry.registerMacro("lastCharMessage", category = MacroCategory.CHAT) { ctx ->
            val messages = ctx.env.context.messages
            val idx = findLastMessageIndex(messages) { !it.isUser && !it.isSystem }
            if (idx != null) messages[idx].text else ""
        }
        registry.registerMacro("firstIncludedMessageId", category = MacroCategory.CHAT, returnTypes = setOf(MacroValueType.INTEGER)) { ctx ->
            ctx.env.state.firstIncludedMessageId?.toString().orEmpty()
        }
        registry.registerMacro("firstDisplayedMessageId", category = MacroCategory.CHAT, returnTypes = setOf(MacroValueType.INTEGER)) { ctx ->
            ctx.env.state.firstDisplayedMessageId?.toString().orEmpty()
        }
        registry.registerMacro("lastSwipeId", category = MacroCategory.CHAT, returnTypes = setOf(MacroValueType.INTEGER)) { ctx ->
            val fromMessage = ctx.env.context.messages.lastOrNull()?.swipeCount
            (fromMessage ?: ctx.env.state.lastSwipeId)?.toString().orEmpty()
        }
        registry.registerMacro("currentSwipeId", category = MacroCategory.CHAT, returnTypes = setOf(MacroValueType.INTEGER)) { ctx ->
            val fromMessage = ctx.env.context.messages.lastOrNull()?.swipeId?.plus(1)
            (fromMessage ?: ctx.env.state.currentSwipeId)?.toString().orEmpty()
        }
        registry.registerMacro("allChatRange", category = MacroCategory.CHAT) { ctx ->
            val messages = ctx.env.context.messages
            if (messages.isEmpty()) "" else "0-${messages.lastIndex}"
        }
    }

    fun registerTimeMacros(registry: MacroRegistry) {
        registry.registerMacro(
            name = "time",
            category = MacroCategory.TIME,
            unnamedArgs = listOf(MacroArgDef("offset", optional = true)),
            handler = { ctx -> MacroTime.formatTime(ctx.env.context.clock, ctx.unnamedArgs.firstOrNull()) },
        )
        registry.registerMacro("date", category = MacroCategory.TIME) { ctx ->
            MacroTime.formatDate(ctx.env.context.clock)
        }
        registry.registerMacro("weekday", category = MacroCategory.TIME) { ctx ->
            MacroTime.formatWeekday(ctx.env.context.clock)
        }
        registry.registerMacro("isotime", category = MacroCategory.TIME) { ctx ->
            MacroTime.formatIsoTime(ctx.env.context.clock)
        }
        registry.registerMacro("isodate", category = MacroCategory.TIME) { ctx ->
            MacroTime.formatIsoDate(ctx.env.context.clock)
        }
        registry.registerMacro(
            name = "datetimeformat",
            category = MacroCategory.TIME,
            unnamedArgs = listOf(MacroArgDef("format")),
            handler = { ctx -> MacroTime.formatMoment(ctx.env.context.clock, ctx.unnamedArgs.firstOrNull().orEmpty()) },
        )
        registry.registerMacro(
            name = "idleDuration",
            aliases = listOf(MacroAliasDef("idle_duration", visible = false)),
            category = MacroCategory.TIME,
            handler = { ctx -> MacroTime.idleDuration(ctx.env.context.messages, ctx.env.context.clock) },
        )
        registry.registerMacro(
            name = "timeDiff",
            category = MacroCategory.TIME,
            unnamedArgs = listOf(MacroArgDef("left"), MacroArgDef("right")),
            handler = { ctx ->
                MacroTime.timeDiff(
                    ctx.unnamedArgs.getOrNull(0).orEmpty(),
                    ctx.unnamedArgs.getOrNull(1).orEmpty(),
                    ctx.env.context.clock,
                )
            },
        )
    }

    fun registerVariableMacros(registry: MacroRegistry) {
        // Local variable macros
        registry.registerMacro(
            name = "setvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("value")),
            handler = { ctx ->
                MacroVariables.set(ctx.env.localVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[1])
                ""
            },
        )
        registry.registerMacro(
            name = "addvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("value")),
            handler = { ctx ->
                MacroVariables.add(ctx.env.localVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[1])
                ""
            },
        )
        registry.registerMacro(
            name = "incvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            returnTypes = setOf(MacroValueType.NUMBER),
            handler = { ctx -> MacroVariables.increment(ctx.env.localVariables, ctx.unnamedArgs[0]) },
        )
        registry.registerMacro(
            name = "decvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            returnTypes = setOf(MacroValueType.NUMBER),
            handler = { ctx -> MacroVariables.decrement(ctx.env.localVariables, ctx.unnamedArgs[0]) },
        )
        registry.registerMacro(
            name = "getvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            handler = { ctx -> MacroVariables.get(ctx.env.localVariables, ctx.unnamedArgs[0]) },
        )
        registry.registerMacro(
            name = "hasvar",
            aliases = listOf(MacroAliasDef("varexists")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            returnTypes = setOf(MacroValueType.BOOLEAN),
            handler = { ctx -> MacroVariables.has(ctx.env.localVariables, ctx.unnamedArgs[0]).toString() },
        )
        registry.registerMacro(
            name = "deletevar",
            aliases = listOf(MacroAliasDef("flushvar")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            handler = { ctx ->
                MacroVariables.delete(ctx.env.localVariables, ctx.unnamedArgs[0])
                ""
            },
        )
        registry.registerMacro(
            name = "setvarkey",
            aliases = listOf(MacroAliasDef("setvarindex")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("key"), MacroArgDef("value")),
            handler = { ctx ->
                MacroVariables.set(ctx.env.localVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[2], keyPath = ctx.unnamedArgs[1])
                ""
            },
        )
        registry.registerMacro(
            name = "getvarkey",
            aliases = listOf(MacroAliasDef("getvarindex")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("key")),
            handler = { ctx ->
                MacroVariables.get(ctx.env.localVariables, ctx.unnamedArgs[0], keyPath = ctx.unnamedArgs[1])
            },
        )
        // Shorthand {{var::name}} (get) / {{var::name::value}} (set)
        registry.registerMacro(
            name = "var",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("value", optional = true)),
            handler = { ctx ->
                if (ctx.unnamedArgs.size >= 2) {
                    MacroVariables.set(ctx.env.localVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[1])
                    ""
                } else {
                    MacroVariables.get(ctx.env.localVariables, ctx.unnamedArgs[0])
                }
            },
        )

        // Global variable macros
        registry.registerMacro(
            name = "setglobalvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("value")),
            handler = { ctx ->
                MacroVariables.set(ctx.env.globalVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[1])
                ""
            },
        )
        registry.registerMacro(
            name = "addglobalvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("value")),
            handler = { ctx ->
                MacroVariables.add(ctx.env.globalVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[1])
                ""
            },
        )
        registry.registerMacro(
            name = "incglobalvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            returnTypes = setOf(MacroValueType.NUMBER),
            handler = { ctx -> MacroVariables.increment(ctx.env.globalVariables, ctx.unnamedArgs[0]) },
        )
        registry.registerMacro(
            name = "decglobalvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            returnTypes = setOf(MacroValueType.NUMBER),
            handler = { ctx -> MacroVariables.decrement(ctx.env.globalVariables, ctx.unnamedArgs[0]) },
        )
        registry.registerMacro(
            name = "getglobalvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            handler = { ctx -> MacroVariables.get(ctx.env.globalVariables, ctx.unnamedArgs[0]) },
        )
        registry.registerMacro(
            name = "hasglobalvar",
            aliases = listOf(MacroAliasDef("globalvarexists")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            returnTypes = setOf(MacroValueType.BOOLEAN),
            handler = { ctx -> MacroVariables.has(ctx.env.globalVariables, ctx.unnamedArgs[0]).toString() },
        )
        registry.registerMacro(
            name = "deleteglobalvar",
            aliases = listOf(MacroAliasDef("flushglobalvar")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name")),
            handler = { ctx ->
                MacroVariables.delete(ctx.env.globalVariables, ctx.unnamedArgs[0])
                ""
            },
        )
        registry.registerMacro(
            name = "setglobalvarkey",
            aliases = listOf(MacroAliasDef("setglobalvarindex")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("key"), MacroArgDef("value")),
            handler = { ctx ->
                MacroVariables.set(ctx.env.globalVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[2], keyPath = ctx.unnamedArgs[1])
                ""
            },
        )
        registry.registerMacro(
            name = "getglobalvarkey",
            aliases = listOf(MacroAliasDef("getglobalvarindex")),
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("key")),
            handler = { ctx ->
                MacroVariables.get(ctx.env.globalVariables, ctx.unnamedArgs[0], keyPath = ctx.unnamedArgs[1])
            },
        )
        // Shorthand {{globalvar::name}} (get) / {{globalvar::name::value}} (set)
        registry.registerMacro(
            name = "globalvar",
            category = MacroCategory.VARIABLE,
            unnamedArgs = listOf(MacroArgDef("name"), MacroArgDef("value", optional = true)),
            handler = { ctx ->
                if (ctx.unnamedArgs.size >= 2) {
                    MacroVariables.set(ctx.env.globalVariables, ctx.unnamedArgs[0], ctx.unnamedArgs[1])
                    ""
                } else {
                    MacroVariables.get(ctx.env.globalVariables, ctx.unnamedArgs[0])
                }
            },
        )
    }

    private fun evaluateIfMacro(ctx: MacroExecutionContext): String {
        val rawCondition = ctx.unnamedArgs.getOrNull(0).orEmpty()
        val rawContent = ctx.unnamedArgs.getOrNull(1).orEmpty()

        val inverted = LEADING_BANG_REGEX.containsMatchIn(rawCondition)
        val strippedCondition = if (inverted) LEADING_BANG_REGEX.replaceFirst(rawCondition, "") else rawCondition

        var condition = ctx.resolve(strippedCondition, 0)

        val trimmedCondition = condition.trim()
        val varMatch = VAR_SHORTHAND_CONDITION_REGEX.matchEntire(trimmedCondition)
        if (varMatch != null) {
            val prefix = varMatch.groupValues[1]
            val varName = varMatch.groupValues[2]
            val store = if (prefix == ".") ctx.env.localVariables else ctx.env.globalVariables
            condition = MacroVariables.get(store, varName)
        } else {
            val dynamicDef = ctx.env.dynamicMacros[trimmedCondition.lowercase()]
            val isZeroArgDynamic = when (dynamicDef) {
                is MacroDynamicValue.Text, is MacroDynamicValue.Handler -> true
                is MacroDynamicValue.Definition -> dynamicDef.definition.minArgs == 0
                null -> false
            }
            val macroDef = ctx.registry.getPrimaryMacro(trimmedCondition)
            if (isZeroArgDynamic || (macroDef != null && macroDef.minArgs == 0)) {
                condition = ctx.resolve("{{$trimmedCondition}}", 0)
            }
        }

        var isFalsy = condition.isEmpty() || MacroRegistry.isFalseBoolean(condition)
        if (inverted) isFalsy = !isFalsy

        val (thenBranch, elseBranch, elseOffset) = splitOnTopLevelElse(rawContent)
        val chosenBranch = if (!isFalsy) thenBranch else elseBranch ?: return ""
        val branchOffsetDelta = if (!isFalsy) 0 else elseOffset

        val resolved = ctx.resolve(chosenBranch, branchOffsetDelta)
        return if (ctx.flags.preserveWhitespace) resolved else ctx.trimContent(resolved, true)
    }

    private data class SplitIfBranches(
        val thenBranch: String,
        val elseBranch: String?,
        val elseStartDelta: Int,
    )

    private fun splitOnTopLevelElse(content: String): SplitIfBranches {
        val doc = MacroParser.parseDocument(content)
        var depth = 0
        for (item in doc.items) {
            if (item !is MacroCallNode) continue
            val isClosing = item.isClosingTag(content)
            val nameLower = item.name.lowercase()
            if (nameLower == "if" && !isClosing && item.arguments.size == 1) {
                depth++
            } else if (nameLower == "if" && isClosing) {
                depth--
            } else if (nameLower == "else" && !isClosing && depth == 0) {
                val elseStart = item.endOffset + 1
                return SplitIfBranches(
                    thenBranch = content.substring(0, item.startOffset),
                    elseBranch = content.substring(elseStart),
                    elseStartDelta = elseStart,
                )
            }
        }
        return SplitIfBranches(content, null, 0)
    }

    private fun findLastMessageIndex(
        messages: List<MacroMessage>,
        filter: ((MacroMessage) -> Boolean)? = null,
    ): Int? {
        for (i in messages.lastIndex downTo 0) {
            val msg = messages[i]
            if (msg.swipeId != null && msg.swipeCount != null && msg.swipeId >= msg.swipeCount) {
                continue
            }
            if (filter == null || filter(msg)) return i
        }
        return null
    }

    internal fun parseRandomList(args: List<String>): List<String> {
        if (args.isEmpty()) return emptyList()
        if (args.size != 1) return args.map(::unescapeComma)
        val value = args[0]
        if (value.contains("::")) {
            return value.split("::").map { unescapeComma(it.trim()) }
        }
        if (!value.contains(',')) {
            return listOf(unescapeComma(value.trim()))
        }
        val marker = "\u0000"
        return value.replace("\\,", marker).split(',').map { it.trim().replace(marker, ",") }
    }

    private fun unescapeComma(value: String): String = value.replace("\\,", ",")

    internal fun stableIndex(
        chatSeed: String,
        rawContent: String,
        macroOffset: Int,
        rerollSeed: String,
        size: Int,
    ): Int {
        if (size <= 0) return 0
        val seed = if (rerollSeed.isEmpty()) {
            "$chatSeed\u0000$rawContent\u0000$macroOffset"
        } else {
            "$chatSeed\u0000$rawContent\u0000$macroOffset\u0000$rerollSeed"
        }
        val hash = MacroEnvBuilder.fnv1a64(seed)
        return Math.floorMod(hash, size.toLong()).toInt()
    }

    internal fun rollDice(rawSpec: String, random: Random): String {
        var spec = rawSpec.trim()
        if (spec.isEmpty()) return ""
        if (DIGITS_ONLY_REGEX.matches(spec)) {
            spec = "1d$spec"
        }
        val match = ROLL_FORMULA_REGEX.matchEntire(spec) ?: return ""
        val countText = match.groupValues[1]
        val count = if (countText.isEmpty()) 1 else (countText.toIntOrNull() ?: return "")
        val safeCount = count.coerceIn(0, MAX_ROLL_COUNT)
        val sides = match.groupValues[2].toIntOrNull() ?: return ""
        if (sides <= 0) return ""
        val sign = match.groupValues[3]
        val modDigits = match.groupValues[4]
        val modifier = if (modDigits.isEmpty()) 0 else {
            val mag = modDigits.toIntOrNull() ?: return ""
            if (sign == "-") -mag else mag
        }
        var total = modifier.toLong()
        repeat(safeCount) {
            total += random.nextInt(1, sides + 1)
        }
        return total.toString()
    }

    private fun reverseCodePoints(value: String): String {
        if (value.length <= 1) return value
        val codePoints = value.codePoints().toArray()
        val out = StringBuilder(value.length)
        for (i in codePoints.lastIndex downTo 0) {
            out.appendCodePoint(codePoints[i])
        }
        return out.toString()
    }
}
