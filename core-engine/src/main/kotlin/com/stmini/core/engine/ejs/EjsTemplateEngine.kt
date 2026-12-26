package com.stmini.core.engine.ejs

import com.stmini.core.engine.regex.JsRegexTranslator
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import kotlin.random.Random

/**
 * Execution context passed into [EjsTemplateEngine].
 * All external dependencies are abstracted via lightweight Port interfaces with no-op defaults,
 * enabling standalone testing and one-line adapter wiring in PromptManager / ChatFacadeImpl.
 */
data class EjsEvaluationContext(
    val variables: EjsVariableStore = EjsVariableStore(),
    val hostData: EjsHostDataProvider = EjsHostDataProvider.EMPTY,
    val worldInfo: EjsWorldInfoProvider = EjsWorldInfoProvider.EMPTY,
    val macroExpander: EjsMacroExpander = EjsMacroExpander.IDENTITY,
    val regexRunner: EjsRegexRunner = EjsRegexRunner.IDENTITY,
    val injectionSession: EjsInjectionSession = EjsInjectionSession(),
    val tempRegex: EjsTempRegexManager = EjsTempRegexManager(),
    val sharedDefines: MutableMap<String, EjsValue> = LinkedHashMap(),
    val extraGlobals: Map<String, EjsValue> = emptyMap(),
    val messageId: Int? = null,
    val swipeId: Int? = null,
    val activatedWorldInfo: MutableList<WorldInfoEntry> = mutableListOf(),
)

/**
 * Structured result returned by [EjsTemplateEngine.evalTemplateSafe].
 */
data class EjsEvaluationResult(
    val output: String,
    val success: Boolean,
    val error: EjsException? = null,
    val variableSnapshot: EjsVariableSnapshot,
    val activatedWorldInfo: List<WorldInfoEntry> = emptyList(),
    val stepsExecuted: Int = 0,
)

/**
 * Pure-JVM `ST-Prompt-Template` compatible EJS template engine.
 *
 * Exposes the full ST-Prompt-Template runtime context (`getvar`/`setvar`/`incvar`/`decvar`/
 * `hasvar`/`delvar`/`insvar`/`patchVariables`, `parseJSON`/`jsonPatch`, `getwi`/`getchr`/`getchat`/
 * `matchChat`/`getpreset`/`getqr`/`getModel`, `injectPrompt`/`getPromptsInjected`,
 * `activateRegex`/`deactivateRegex`/`applyRegex`, `evalTemplate`/`define`, and `_` Lodash).
 */
class EjsTemplateEngine(
    private val defaultOptions: EjsOptions = EjsOptions(),
) {
    fun compile(template: String, options: EjsOptions = defaultOptions): EjsCompiledTemplate =
        EjsTemplateParser.parse(template, options)

    fun evalTemplate(
        template: String,
        context: EjsEvaluationContext = EjsEvaluationContext(),
        options: EjsOptions = defaultOptions,
    ): String {
        if (!EjsTemplateParser.hasTemplateTags(template, options)) {
            return template
        }
        val compiled = compile(template, options)
        return evalCompiled(compiled, context)
    }

    fun evalCompiled(
        compiled: EjsCompiledTemplate,
        context: EjsEvaluationContext = EjsEvaluationContext(),
    ): String = evalCompiledInternal(compiled, context, nestedDepth = 0).first

    fun evalTemplateSafe(
        template: String,
        context: EjsEvaluationContext = EjsEvaluationContext(),
        options: EjsOptions = defaultOptions,
    ): EjsEvaluationResult {
        if (!EjsTemplateParser.hasTemplateTags(template, options)) {
            return EjsEvaluationResult(
                output = template,
                success = true,
                variableSnapshot = context.variables.snapshot(),
                activatedWorldInfo = context.activatedWorldInfo.toList(),
                stepsExecuted = 0,
            )
        }
        return try {
            val compiled = compile(template, options)
            val (output, steps) = evalCompiledInternal(compiled, context, nestedDepth = 0)
            EjsEvaluationResult(
                output = output,
                success = true,
                variableSnapshot = context.variables.snapshot(),
                activatedWorldInfo = context.activatedWorldInfo.toList(),
                stepsExecuted = steps,
            )
        } catch (e: EjsException) {
            EjsEvaluationResult(
                output = template,
                success = false,
                error = e,
                variableSnapshot = context.variables.snapshot(),
                activatedWorldInfo = context.activatedWorldInfo.toList(),
                stepsExecuted = 0,
            )
        }
    }

    /**
     * Builds the ST-Prompt-Template execution context object (`prepareContext`).
     */
    fun prepareContext(
        context: EjsEvaluationContext,
        options: EjsOptions = defaultOptions,
    ): EjsValue.Obj = buildContextObject(context, options, nestedDepth = 0)

    private fun evalCompiledInternal(
        compiled: EjsCompiledTemplate,
        context: EjsEvaluationContext,
        nestedDepth: Int,
    ): Pair<String, Int> {
        if (nestedDepth > MAX_NESTED_EVAL_DEPTH) {
            throw EjsLimitExceededException("Maximum nested evalTemplate depth ($MAX_NESTED_EVAL_DEPTH) exceeded")
        }
        if (context.messageId != null || context.swipeId != null) {
            context.variables.precache(context.messageId, context.swipeId)
        }
        val rootEnv = EjsEnvironment(isFunctionScope = true)
        EjsStdLib.installGlobals(rootEnv)

        val contextObj = buildContextObject(context, compiled.options, nestedDepth)
        val withEnv = EjsEnvironment(parent = rootEnv, isFunctionScope = true, backingObject = contextObj)
        val evaluator = EjsScriptEvaluator(compiled.options, withEnv, defaultThis = contextObj)
        val output = evaluator.evaluateProgram(compiled.program, compiled)
        return output to evaluator.stepsExecuted
    }

    private fun buildContextObject(
        ctx: EjsEvaluationContext,
        options: EjsOptions,
        nestedDepth: Int,
    ): EjsValue.Obj {
        val obj = EjsValue.Obj()
        val vars = ctx.variables
        val host = ctx.hostData
        val wiProvider = ctx.worldInfo
        val session = ctx.injectionSession
        val tempRegex = ctx.tempRegex

        // Live getters
        obj.getters["variables"] = { vars.cache }
        obj.getters["model"] = { EjsValue.Str(host.generatingModel) }
        obj.getters["chatId"] = { EjsValue.Str(host.chatId) }
        obj.getters["charAvatar"] = { EjsValue.Str(host.charAvatar) }
        obj.getters["lastUserMessageId"] = {
            val msgs = host.getChatMessages()
            EjsValue.Num(msgs.indexOfLast { it.isUser }.toDouble())
        }
        obj.getters["lastUserMessage"] = {
            val msgs = host.getChatMessages()
            EjsValue.Str(msgs.lastOrNull { it.isUser }?.content ?: "")
        }
        obj.getters["lastCharMessageId"] = {
            val msgs = host.getChatMessages()
            EjsValue.Num(msgs.indexOfLast { !it.isUser && !it.isSystem }.toDouble())
        }
        obj.getters["lastCharMessage"] = {
            val msgs = host.getChatMessages()
            EjsValue.Str(msgs.lastOrNull { !it.isUser && !it.isSystem }?.content ?: "")
        }
        obj.getters["lastMessageId"] = {
            val msgs = host.getChatMessages()
            EjsValue.Num((msgs.size - 1).toDouble())
        }

        // Basic metadata properties
        obj.setProp("userName", EjsValue.Str(host.userName))
        obj.setProp("charName", EjsValue.Str(host.charName))
        obj.setProp("assistantName", EjsValue.Str(host.charName))
        obj.setProp("characterId", EjsValue.Num(host.characterId.toDouble()))
        obj.setProp("groupId", host.groupId?.let { EjsValue.Str(it) } ?: EjsValue.Null)
        obj.setProp("userAvatar", EjsValue.Str(host.userAvatar))
        obj.setProp("charLoreBook", EjsValue.Str(host.charLoreBook))
        obj.setProp("userLoreBook", EjsValue.Str(host.userLoreBook))
        obj.setProp("chatLoreBook", EjsValue.Str(host.chatLoreBook))

        // ---- Variables API ----
        fun keyArg(v: EjsValue?): String? =
            if (v == null || v === EjsValue.Undefined || v === EjsValue.Null) null else EjsValues.toJsString(v)

        fun bindScopedVarHelpers(scope: EjsVariableScope, prefix: String) {
            obj.setProp("get${prefix}Var", EjsValue.NativeFunc("get${prefix}Var") { _, args, _ ->
                val opt = EjsVarOptions.fromEjsValue(args.getOrNull(1)).copy(scope = scope)
                vars.getVariable(keyArg(args.getOrNull(0)), opt)
            })
            obj.setProp("set${prefix}Var", EjsValue.NativeFunc("set${prefix}Var") { _, args, _ ->
                val opt = EjsVarOptions.fromEjsValue(args.getOrNull(2)).copy(scope = scope)
                vars.setVariable(keyArg(args.getOrNull(0)), args.getOrElse(1) { EjsValue.Undefined }, opt)
            })
            obj.setProp("inc${prefix}Var", EjsValue.NativeFunc("inc${prefix}Var") { _, args, _ ->
                val key = keyArg(args.getOrNull(0)) ?: return@NativeFunc EjsValue.Undefined
                val delta = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it) } ?: 1.0
                val opt = EjsVarOptions.fromEjsValue(args.getOrNull(2)).copy(outscope = scope)
                vars.increaseVariable(key, delta, opt)
            })
            obj.setProp("dec${prefix}Var", EjsValue.NativeFunc("dec${prefix}Var") { _, args, _ ->
                val key = keyArg(args.getOrNull(0)) ?: return@NativeFunc EjsValue.Undefined
                val delta = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it) } ?: 1.0
                val opt = EjsVarOptions.fromEjsValue(args.getOrNull(2)).copy(outscope = scope)
                vars.decreaseVariable(key, delta, opt)
            })
            obj.setProp("del${prefix}Var", EjsValue.NativeFunc("del${prefix}Var") { _, args, _ ->
                val opt = EjsVarOptions.fromEjsValue(args.getOrNull(2)).copy(scope = scope)
                vars.removeVariable(keyArg(args.getOrNull(0)), args.getOrNull(1), opt)
            })
            obj.setProp("insert${prefix}Var", EjsValue.NativeFunc("insert${prefix}Var") { _, args, _ ->
                val opt = EjsVarOptions.fromEjsValue(args.getOrNull(3)).copy(scope = scope)
                vars.insertVariable(keyArg(args.getOrNull(0)), args.getOrElse(1) { EjsValue.Undefined }, args.getOrNull(2), opt)
            })
        }

        obj.setProp("getvar", EjsValue.NativeFunc("getvar") { _, args, _ ->
            vars.getVariable(keyArg(args.getOrNull(0)), EjsVarOptions.fromEjsValue(args.getOrNull(1)))
        })
        obj.setProp("setvar", EjsValue.NativeFunc("setvar") { _, args, _ ->
            vars.setVariable(
                keyArg(args.getOrNull(0)),
                args.getOrElse(1) { EjsValue.Undefined },
                EjsVarOptions.fromEjsValue(args.getOrNull(2)),
            )
        })
        obj.setProp("incvar", EjsValue.NativeFunc("incvar") { _, args, _ ->
            val key = keyArg(args.getOrNull(0)) ?: return@NativeFunc EjsValue.Undefined
            val delta = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it) } ?: 1.0
            vars.increaseVariable(key, delta, EjsVarOptions.fromEjsValue(args.getOrNull(2)))
        })
        obj.setProp("decvar", EjsValue.NativeFunc("decvar") { _, args, _ ->
            val key = keyArg(args.getOrNull(0)) ?: return@NativeFunc EjsValue.Undefined
            val delta = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it) } ?: 1.0
            vars.decreaseVariable(key, delta, EjsVarOptions.fromEjsValue(args.getOrNull(2)))
        })
        obj.setProp("hasvar", EjsValue.NativeFunc("hasvar") { _, args, _ ->
            EjsValue.Bool(vars.hasVariable(keyArg(args.getOrNull(0)), EjsVarOptions.fromEjsValue(args.getOrNull(1))))
        })
        obj.setProp("delvar", EjsValue.NativeFunc("delvar") { _, args, _ ->
            // Support delvar(key, opts) as well as delvar(key, indexOrItem, opts)
            val arg1 = args.getOrNull(1)
            val arg2 = args.getOrNull(2)
            if (arg2 == null && arg1 is EjsValue.Obj && isVarOptionLikeObject(arg1)) {
                vars.removeVariable(keyArg(args.getOrNull(0)), null, EjsVarOptions.fromEjsValue(arg1))
            } else {
                vars.removeVariable(keyArg(args.getOrNull(0)), arg1, EjsVarOptions.fromEjsValue(arg2))
            }
        })
        obj.setProp("insvar", EjsValue.NativeFunc("insvar") { _, args, _ ->
            vars.insertVariable(
                keyArg(args.getOrNull(0)),
                args.getOrElse(1) { EjsValue.Undefined },
                args.getOrNull(2),
                EjsVarOptions.fromEjsValue(args.getOrNull(3)),
            )
        })
        obj.setProp("patchVariables", EjsValue.NativeFunc("patchVariables") { _, args, _ ->
            vars.patchVariables(
                keyArg(args.getOrNull(0)),
                args.getOrElse(1) { EjsValue.Arr() },
                EjsVarOptions.fromEjsValue(args.getOrNull(2)),
            )
        })
        obj.setProp("findVariables", EjsValue.NativeFunc("findVariables") { _, args, _ ->
            val key = keyArg(args.getOrNull(0))
            val msgId = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() }
            vars.findPreviousMessageVariables(msgId, key)
        })
        bindScopedVarHelpers(EjsVariableScope.LOCAL, "Local")
        bindScopedVarHelpers(EjsVariableScope.GLOBAL, "Global")
        bindScopedVarHelpers(EjsVariableScope.MESSAGE, "Message")

        // ---- JSON & RFC 6902 Patch ----
        obj.setProp("parseJSON", EjsValue.NativeFunc("parseJSON") { _, args, _ ->
            EjsJsonPatch.parseJsonLenient(EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") }))
        })
        obj.setProp("jsonPatch", EjsValue.NativeFunc("jsonPatch") { _, args, _ ->
            EjsJsonPatch.applyJsonPatch(
                args.getOrElse(0) { EjsValue.Obj() },
                args.getOrElse(1) { EjsValue.Arr() },
            )
        })

        // ---- World Info ----
        val getWiFn = EjsValue.NativeFunc("getwi") { _, args, _ ->
            val a0 = args.getOrNull(0) ?: return@NativeFunc EjsValue.Str("")
            val a1 = args.getOrNull(1)
            val a2 = args.getOrNull(2)
            val entry: WorldInfoEntry?
            val extraData: EjsValue.Obj?
            if (a1 == null || a1 === EjsValue.Undefined || a1 is EjsValue.Obj) {
                entry = findWorldInfoEntry(wiProvider, null, a0)
                extraData = a1 as? EjsValue.Obj
            } else {
                entry = findWorldInfoEntry(wiProvider, EjsValues.toJsString(a0), a1)
                extraData = a2 as? EjsValue.Obj
            }
            if (entry == null) return@NativeFunc EjsValue.Str("")
            val processed = ctx.macroExpander.expand(
                ctx.regexRunner.apply(entry.content, EjsRegexPlacement.WORLD_INFO, entry.depth, true),
            )
            val extras = LinkedHashMap(ctx.extraGlobals)
            extraData?.snapshotProperties()?.forEach { (k, v) -> extras[k] = v }
            extras["world_info"] = worldInfoEntryToEjs(entry)
            val subCtx = ctx.copy(extraGlobals = extras)
            val rendered = if (EjsTemplateParser.hasTemplateTags(processed, options)) {
                evalCompiledInternal(compile(processed, options.copy(filename = "${entry.source}.${entry.comment}")), subCtx, nestedDepth + 1).first
            } else {
                processed
            }
            EjsValue.Str(rendered)
        }
        obj.setProp("getwi", getWiFn)
        obj.setProp("getWorldInfo", getWiFn)

        obj.setProp("getWorldInfoData", EjsValue.NativeFunc("getWorldInfoData") { _, args, _ ->
            val book = args.firstOrNull()?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsString(it) }
            EjsValue.Arr(wiProvider.getWorldInfoEntries(book).mapTo(mutableListOf()) { worldInfoEntryToEjs(it) })
        })
        obj.setProp("getEnabledLoreBooks", EjsValue.NativeFunc("getEnabledLoreBooks") { _, _, _ ->
            EjsValue.Arr(wiProvider.getEnabledLoreBooks().mapTo(mutableListOf()) { EjsValue.Str(it) })
        })
        obj.setProp("getEnabledWorldInfoEntries", EjsValue.NativeFunc("getEnabledWorldInfoEntries") { _, _, _ ->
            EjsValue.Arr(wiProvider.getEnabledWorldInfoEntries().mapTo(mutableListOf()) { worldInfoEntryToEjs(it) })
        })
        obj.setProp("selectActivatedEntries", EjsValue.NativeFunc("selectActivatedEntries") { _, args, _ ->
            val entriesArg = (args.getOrNull(0) as? EjsValue.Arr)?.elements.orEmpty()
            val keywords = extractKeywords(args.getOrNull(1))
            val cond = args.getOrNull(2) as? EjsValue.Obj
            val allEntries = wiProvider.getEnabledWorldInfoEntries()
            val uidSet = entriesArg.mapNotNull { (it as? EjsValue.Obj)?.getProp("uid")?.let(EjsValues::toJsString) }.toSet()
            val targetEntries = if (uidSet.isNotEmpty()) allEntries.filter { it.uid in uidSet } else allEntries
            val activated = selectWorldInfoEntries(targetEntries, keywords, cond, ctx.macroExpander)
            EjsValue.Arr(activated.mapTo(mutableListOf()) { worldInfoEntryToEjs(it) })
        })
        obj.setProp("getWorldInfoActivatedData", EjsValue.NativeFunc("getWorldInfoActivatedData") { _, args, _ ->
            val book = args.getOrNull(0)?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsString(it) }
            val keywords = extractKeywords(args.getOrNull(1))
            val cond = args.getOrNull(2) as? EjsValue.Obj
            val activated = selectWorldInfoEntries(wiProvider.getWorldInfoEntries(book), keywords, cond, ctx.macroExpander)
            EjsValue.Arr(activated.mapTo(mutableListOf()) { worldInfoEntryToEjs(it) })
        })
        val activateWiFn = EjsValue.NativeFunc("activateWorldInfo") { _, args, _ ->
            val a0 = args.getOrNull(0) ?: return@NativeFunc EjsValue.Null
            val a1 = args.getOrNull(1)
            val a2 = args.getOrNull(2)
            val entry: WorldInfoEntry?
            val force: Boolean
            if (a1 == null || a1 === EjsValue.Undefined || a1 is EjsValue.Bool) {
                entry = findWorldInfoEntry(wiProvider, null, a0)
                force = a1 is EjsValue.Bool && a1.value
            } else {
                entry = findWorldInfoEntry(wiProvider, EjsValues.toJsString(a0), a1)
                force = a2 is EjsValue.Bool && a2.value
            }
            if (entry == null) return@NativeFunc EjsValue.Null
            val activated = entry.copy(
                disabled = false,
                constant = if (force) true else entry.constant,
                ignoreBudget = force || entry.ignoreBudget,
            )
            ctx.activatedWorldInfo.removeAll { it.uid == activated.uid && it.source == activated.source }
            ctx.activatedWorldInfo += activated
            worldInfoEntryToEjs(activated)
        }
        obj.setProp("activateWorldInfo", activateWiFn)
        obj.setProp("activewi", activateWiFn)
        obj.setProp("activateWorldInfoByKeywords", EjsValue.NativeFunc("activateWorldInfoByKeywords") { _, args, _ ->
            val keywords = extractKeywords(args.getOrNull(0))
            val cond = args.getOrNull(1) as? EjsValue.Obj
            val force = cond?.getProp("force")?.let(EjsValues::toTruthy) ?: false
            val activated = selectWorldInfoEntries(wiProvider.getEnabledWorldInfoEntries(), keywords, cond, ctx.macroExpander)
            for (e in activated) {
                val forced = e.copy(disabled = false, constant = if (force) true else e.constant, ignoreBudget = force || e.ignoreBudget)
                ctx.activatedWorldInfo.removeAll { it.uid == forced.uid && it.source == forced.source }
                ctx.activatedWorldInfo += forced
            }
            EjsValue.Arr(activated.mapTo(mutableListOf()) { worldInfoEntryToEjs(it) })
        })

        // ---- Characters ----
        val getCharDataFn = EjsValue.NativeFunc("getCharaData") { _, args, _ ->
            val charInfo = findCharacter(host, args.firstOrNull()) ?: return@NativeFunc EjsValue.Null
            characterInfoToEjs(charInfo)
        }
        obj.setProp("getCharaData", getCharDataFn)
        obj.setProp("getCharData", getCharDataFn)

        val getChrFn = EjsValue.NativeFunc("getchr") { _, args, _ ->
            val charInfo = findCharacter(host, args.getOrNull(0)) ?: return@NativeFunc EjsValue.Str("")
            val tpl = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }
                ?.let { EjsValues.toJsString(it) }
                ?: DEFAULT_CHAR_TEMPLATE
            val extraData = args.getOrNull(2) as? EjsValue.Obj
            val extras = LinkedHashMap(ctx.extraGlobals)
            extraData?.snapshotProperties()?.forEach { (k, v) -> extras[k] = v }
            for ((k, v) in characterDefineMap(charInfo)) extras[k] = v
            extras["chara_name"] = EjsValue.Str(charInfo.name)
            val subCtx = ctx.copy(extraGlobals = extras)
            val rendered = if (EjsTemplateParser.hasTemplateTags(tpl, options)) {
                evalCompiledInternal(compile(tpl, options.copy(filename = "char/${charInfo.name}")), subCtx, nestedDepth + 1).first
            } else {
                tpl
            }
            EjsValue.Str(ctx.macroExpander.expand(rendered))
        }
        obj.setProp("getchr", getChrFn)
        obj.setProp("getchar", getChrFn)
        obj.setProp("getChara", getChrFn)

        // ---- Chat Messages ----
        val getChatMsgFn = EjsValue.NativeFunc("getChatMessage") { _, args, _ ->
            val rawIdx = args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: -1
            val role = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }
                ?.let { EjsValues.toJsString(it).lowercase() }
            val filtered = filterMessagesByRole(host.getChatMessages(), role)
            val idx = if (rawIdx >= 0) rawIdx else filtered.size + rawIdx
            val msg = filtered.getOrNull(idx) ?: return@NativeFunc EjsValue.Str("")
            EjsValue.Str(processChatMessage(msg, host.getChatMessages().size, ctx))
        }
        obj.setProp("getChatMessage", getChatMsgFn)
        obj.setProp("getchat", getChatMsgFn)

        obj.setProp("getChatMessages", EjsValue.NativeFunc("getChatMessages") { _, args, _ ->
            val all = host.getChatMessages()
            val list = resolveChatMessagesSlice(all, args)
            EjsValue.Arr(list.mapTo(mutableListOf()) { EjsValue.Str(processChatMessage(it, all.size, ctx)) })
        })

        val matchChatFn = EjsValue.NativeFunc("matchChatMessages") { _, args, _ ->
            val patArg = args.getOrNull(0) ?: return@NativeFunc EjsValue.Bool(false)
            val optObj = args.getOrNull(1) as? EjsValue.Obj
            val start = optObj?.getProp("start")?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: -2
            val endVal = optObj?.getProp("end")?.takeUnless { it === EjsValue.Undefined }
            val roleVal = optObj?.getProp("role")?.takeUnless { it === EjsValue.Undefined }
            val andMode = optObj?.getProp("and")?.let(EjsValues::toTruthy) ?: false

            val sliceArgs = mutableListOf<EjsValue>(EjsValue.Num(start.toDouble()))
            if (endVal != null) sliceArgs += endVal
            if (roleVal != null) sliceArgs += roleVal

            val all = host.getChatMessages()
            val msgs = resolveChatMessagesSlice(all, sliceArgs).map { processChatMessage(it, all.size, ctx) }
            val patterns = if (patArg is EjsValue.Arr) patArg.elements else listOf(patArg)

            val matched = msgs.any { content ->
                if (andMode) patterns.all { matchesPattern(content, it) }
                else patterns.any { matchesPattern(content, it) }
            }
            EjsValue.Bool(matched)
        }
        obj.setProp("matchChatMessages", matchChatFn)
        obj.setProp("matchChat", matchChatFn)

        // ---- Presets ----
        val getPresetFn = EjsValue.NativeFunc("getpreset") { _, args, _ ->
            val query = args.getOrNull(0) ?: return@NativeFunc EjsValue.Str("")
            val extraData = args.getOrNull(1) as? EjsValue.Obj
            val prompt = host.getPresetPrompts().firstOrNull { matchesNameOrRegex(it.name, query) || matchesNameOrRegex(it.identifier, query) }
                ?: return@NativeFunc EjsValue.Str("")
            val extras = LinkedHashMap(ctx.extraGlobals)
            extraData?.snapshotProperties()?.forEach { (k, v) -> extras[k] = v }
            extras["prompt_name"] = EjsValue.Str(prompt.name)
            val subCtx = ctx.copy(extraGlobals = extras)
            val rendered = if (EjsTemplateParser.hasTemplateTags(prompt.content, options)) {
                evalCompiledInternal(compile(prompt.content, options.copy(filename = "preset/${prompt.name}")), subCtx, nestedDepth + 1).first
            } else {
                prompt.content
            }
            EjsValue.Str(ctx.macroExpander.expand(rendered))
        }
        obj.setProp("getpreset", getPresetFn)
        obj.setProp("getprp", getPresetFn)
        obj.setProp("getPresetPrompt", getPresetFn)

        obj.setProp("getModel", EjsValue.NativeFunc("getModel") { _, _, _ ->
            EjsValue.Str(host.generatingModel)
        })

        // ---- Quick Replies ----
        val getQrFn = EjsValue.NativeFunc("getqr") { _, args, _ ->
            val setQuery = args.getOrNull(0) ?: return@NativeFunc EjsValue.Str("")
            val labelQuery = args.getOrNull(1) ?: return@NativeFunc EjsValue.Str("")
            val extraData = args.getOrNull(2) as? EjsValue.Obj
            val qrSet = host.getQuickReplySets().firstOrNull { matchesNameOrRegex(it.name, setQuery) }
                ?: return@NativeFunc EjsValue.Str("")
            val item = qrSet.items.firstOrNull { matchesNameOrRegex(it.label, labelQuery) }
                ?: return@NativeFunc EjsValue.Str("")
            val extras = LinkedHashMap(ctx.extraGlobals)
            extraData?.snapshotProperties()?.forEach { (k, v) -> extras[k] = v }
            extras["qr_name"] = EjsValue.Str(qrSet.name)
            extras["qr_label"] = EjsValue.Str(item.label)
            val subCtx = ctx.copy(extraGlobals = extras)
            val rendered = if (EjsTemplateParser.hasTemplateTags(item.message, options)) {
                evalCompiledInternal(compile(item.message, options.copy(filename = "qr/${qrSet.name}.${item.label}")), subCtx, nestedDepth + 1).first
            } else {
                item.message
            }
            EjsValue.Str(ctx.macroExpander.expand(rendered))
        }
        obj.setProp("getqr", getQrFn)
        obj.setProp("getQuickReply", getQrFn)
        obj.setProp("getQuickReplyData", EjsValue.NativeFunc("getQuickReplyData") { _, args, _ ->
            val setQuery = args.getOrNull(0) ?: return@NativeFunc EjsValue.Null
            val qrSet = host.getQuickReplySets().firstOrNull { matchesNameOrRegex(it.name, setQuery) }
                ?: return@NativeFunc EjsValue.Null
            EjsValue.Obj().apply {
                setProp("name", EjsValue.Str(qrSet.name))
                setProp(
                    "qrList",
                    EjsValue.Arr(qrSet.items.mapTo(mutableListOf()) { qr ->
                        EjsValue.Obj().apply {
                            setProp("label", EjsValue.Str(qr.label))
                            setProp("message", EjsValue.Str(qr.message))
                            setProp("enabled", EjsValue.Bool(qr.enabled))
                        }
                    }),
                )
            }
        })

        // ---- Prompt Injection Session ----
        obj.setProp("injectPrompt", EjsValue.NativeFunc("injectPrompt") { _, args, _ ->
            val key = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            val prompt = EjsValues.toJsString(args.getOrElse(1) { EjsValue.Str("") })
            val order = args.getOrNull(2)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: 100
            val sticky = args.getOrNull(3)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
            val uid = args.getOrNull(4)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsString(it) } ?: ""
            session.injectPrompt(key, prompt, order, sticky, uid)
            EjsValue.Undefined
        })
        obj.setProp("getPromptsInjected", EjsValue.NativeFunc("getPromptsInjected") { _, args, _ ->
            val key = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            val ppList = parsePostProcessList(args.getOrNull(1))
            val outletArg = args.getOrNull(2)
            val outlet = if (outletArg != null && outletArg !== EjsValue.Undefined) {
                EjsValues.toTruthy(outletArg)
            } else {
                session.isForceOutlet()
            }
            EjsValue.Str(session.getPromptsInjected(key, ppList, outlet))
        })
        obj.setProp("hasPromptsInjected", EjsValue.NativeFunc("hasPromptsInjected") { _, args, _ ->
            EjsValue.Bool(session.hasPromptsInjected(EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })))
        })
        obj.setProp("applyOutletPromptsInjected", EjsValue.NativeFunc("applyOutletPromptsInjected") { _, args, _ ->
            val content = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            val recursion = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: 10
            EjsValue.Str(session.applyOutletPromptsInjected(content, recursion))
        })

        // ---- Temp Regex ----
        obj.setProp("activateRegex", EjsValue.NativeFunc("activateRegex") { _, args, _ ->
            val pattern = args.getOrElse(0) { EjsValue.Str("") }
            val replace = args.getOrElse(1) { EjsValue.Str("") }
            val opts = parseTempRegexOptions(args.getOrNull(2) as? EjsValue.Obj)
            EjsValue.Str(tempRegex.activateRegex(pattern, replace, opts))
        })
        obj.setProp("deactivateRegex", EjsValue.NativeFunc("deactivateRegex") { _, args, _ ->
            val query = parseTempRegexQuery(args.getOrNull(0) as? EjsValue.Obj)
            val count = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: 1
            tempRegex.deactivateRegex(query, count)
            EjsValue.Undefined
        })
        obj.setProp("applyRegex", EjsValue.NativeFunc("applyRegex") { _, args, ev ->
            // Supports both applyRegex(content, opts) and ST-Prompt-Template internal applyRegex(env, content, opts)
            val contentArg: EjsValue
            val optsArg: EjsValue.Obj?
            if (args.size >= 2 && args[0] is EjsValue.Obj && args[1] is EjsValue.Str) {
                contentArg = args[1]
                optsArg = args.getOrNull(2) as? EjsValue.Obj
            } else {
                contentArg = args.getOrElse(0) { EjsValue.Str("") }
                optsArg = args.getOrNull(1) as? EjsValue.Obj
            }
            val query = parseTempRegexQuery(optsArg)
            val res = tempRegex.applyRegex(EjsValues.toJsString(contentArg), query) { fn, fnArgs ->
                ev.invokeFunction(fn, obj, fnArgs)
            }
            EjsValue.Str(res)
        })

        // ---- Recursive evalTemplate, define, execute ----
        obj.setProp("evalTemplate", EjsValue.NativeFunc("evalTemplate") { _, args, _ ->
            val subTemplate = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            val dataObj = args.getOrNull(1) as? EjsValue.Obj
            val extras = LinkedHashMap(ctx.extraGlobals)
            dataObj?.snapshotProperties()?.forEach { (k, v) -> extras[k] = v }
            val subCtx = ctx.copy(extraGlobals = extras)
            val rendered = if (EjsTemplateParser.hasTemplateTags(subTemplate, options)) {
                evalCompiledInternal(compile(subTemplate, options.copy(filename = "evalTemplate")), subCtx, nestedDepth + 1).first
            } else {
                subTemplate
            }
            EjsValue.Str(ctx.macroExpander.expand(rendered))
        })

        obj.setProp("define", EjsValue.NativeFunc("define") { _, args, _ ->
            val name = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            var value = args.getOrElse(1) { EjsValue.Undefined }
            val merge = args.getOrNull(2)?.let(EjsValues::toTruthy) ?: false
            val oldValue = ctx.sharedDefines[name] ?: EjsValue.Undefined
            if (merge) {
                if ((oldValue === EjsValue.Undefined || oldValue is EjsValue.Arr) && value is EjsValue.Arr) {
                    val combined = mutableListOf<EjsValue>()
                    if (oldValue is EjsValue.Arr) combined.addAll(oldValue.elements)
                    combined.addAll(value.elements)
                    value = EjsValue.Arr(combined)
                } else if ((oldValue === EjsValue.Undefined || oldValue is EjsValue.Obj) && value is EjsValue.Obj) {
                    val base = if (oldValue is EjsValue.Obj) EjsValues.deepClone(oldValue) else EjsValue.Obj()
                    value = EjsStdLib.mergeValues(base, value, replaceArrays = true)
                }
            }
            ctx.sharedDefines[name] = value
            obj.setProp(name, value)
            oldValue
        })

        obj.setProp("execute", EjsValue.NativeFunc("execute") { _, args, _ ->
            val cmd = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            EjsValue.Str(host.executeSlashCommand(cmd))
        })

        // Shared defines & caller extra globals (applied last so caller overrides take effect)
        for ((k, v) in ctx.sharedDefines) obj.setProp(k, v)
        for ((k, v) in ctx.extraGlobals) obj.setProp(k, v)

        return obj
    }

    private fun isVarOptionLikeObject(obj: EjsValue.Obj): Boolean =
        obj.hasOwn("scope") || obj.hasOwn("results") || obj.hasOwn("flags") ||
            obj.hasOwn("withMsg") || obj.hasOwn("dryRun") || obj.hasOwn("noCache")

    private fun parsePostProcessList(arg: EjsValue?): List<EjsPostProcess> {
        val arr = arg as? EjsValue.Arr ?: return emptyList()
        return arr.elements.mapNotNull { item ->
            val o = item as? EjsValue.Obj ?: return@mapNotNull null
            val search = o.getProp("search").takeUnless { it === EjsValue.Undefined } ?: return@mapNotNull null
            val replace = EjsValues.toJsString(o.getProp("replace"))
            EjsPostProcess(search, replace)
        }
    }

    private fun parseTempRegexOptions(obj: EjsValue.Obj?): EjsTempRegexOptions {
        if (obj == null) return EjsTempRegexOptions()
        fun optBool(key: String): Boolean? =
            obj.getProp(key).takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let(EjsValues::toTruthy)
        fun optInt(key: String): Int? =
            obj.getProp(key).takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsNumber(it).toInt() }
        return EjsTempRegexOptions(
            uuid = obj.getProp("uuid").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value },
            basic = optBool("basic"),
            message = optBool("message"),
            generate = optBool("generate"),
            order = optInt("order") ?: 100,
            sticky = optInt("sticky") ?: 0,
            user = optBool("user") ?: true,
            assistant = optBool("assistant") ?: true,
            system = optBool("system") ?: true,
            worldinfo = optBool("worldinfo"),
            reasoning = optBool("reasoning"),
            minDepth = optInt("minDepth"),
            maxDepth = optInt("maxDepth"),
            before = optBool("before"),
            after = optBool("after") ?: false,
            html = optBool("html") ?: false,
        )
    }

    private fun parseTempRegexQuery(obj: EjsValue.Obj?): EjsTempRegexQuery {
        if (obj == null) return EjsTempRegexQuery()
        fun flag(key: String): Boolean = EjsValues.toTruthy(obj.getProp(key))
        return EjsTempRegexQuery(
            uuid = obj.getProp("uuid").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value },
            basic = flag("basic"),
            message = flag("message"),
            generate = flag("generate"),
            user = flag("user"),
            assistant = flag("assistant"),
            system = flag("system"),
            reasoning = flag("reasoning"),
            worldinfo = flag("worldinfo"),
            before = flag("before"),
            after = flag("after"),
            html = flag("html"),
            depth = obj.getProp("depth").takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsNumber(it).toInt() },
            role = obj.getProp("role").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value.lowercase() },
        )
    }

    private fun findWorldInfoEntry(
        provider: EjsWorldInfoProvider,
        bookName: String?,
        titleOrUid: EjsValue,
    ): WorldInfoEntry? {
        val primary = provider.getWorldInfoEntries(bookName)
        matchWorldInfoEntry(primary, titleOrUid)?.let { return it }
        if (bookName.isNullOrBlank() && titleOrUid !is EjsValue.Num) {
            for (book in provider.getEnabledLoreBooks()) {
                matchWorldInfoEntry(provider.getWorldInfoEntries(book), titleOrUid)?.let { return it }
            }
        }
        return null
    }

    private fun matchWorldInfoEntry(entries: List<WorldInfoEntry>, query: EjsValue): WorldInfoEntry? {
        for (e in entries) {
            when (query) {
                is EjsValue.Num -> {
                    val target = EjsValues.formatNumber(query.value)
                    if (e.uid == target || e.comment == target) return e
                }
                is EjsValue.RegexVal -> {
                    if (query.compiled.containsMatchIn(e.comment)) return e
                }
                else -> {
                    val s = EjsValues.toJsString(query)
                    if (e.comment == s || e.uid == s || matchesNameOrRegex(e.comment, query)) return e
                }
            }
        }
        return null
    }

    private fun extractKeywords(arg: EjsValue?): String = when (arg) {
        null, EjsValue.Undefined, EjsValue.Null -> ""
        is EjsValue.Arr -> arg.elements.joinToString("\n\n") { EjsValues.toJsString(it) }
        else -> EjsValues.toJsString(arg)
    }

    private fun selectWorldInfoEntries(
        entries: List<WorldInfoEntry>,
        keywords: String,
        condObj: EjsValue.Obj?,
        macroExpander: EjsMacroExpander,
    ): List<WorldInfoEntry> {
        val condConstant = condObj?.getProp("constant")?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let(EjsValues::toTruthy)
        val condDisabled = condObj?.getProp("disabled")?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let(EjsValues::toTruthy)
        val condVectorized = condObj?.getProp("vectorized")?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let(EjsValues::toTruthy)

        val activated = mutableListOf<WorldInfoEntry>()
        for (e in entries) {
            if (condConstant != null && e.constant != condConstant) continue
            if (condDisabled != null && e.disabled != condDisabled) continue
            if (condVectorized != null && e.vectorized != condVectorized) continue
            if (e.useProbability && e.probability < Random.nextInt(1, 101)) continue

            val dec = EjsFeatures.parseDecorators(e)
            if (e.constant || dec.has("@@activate")) {
                activated += e
                continue
            }
            if (dec.has("@@dont_activate") || dec.has("@@only_preload")) continue

            val primaryMatch = e.key.any { rawKey ->
                val expanded = macroExpander.expand(rawKey).trim()
                expanded.isNotEmpty() && matchWorldInfoKey(keywords, expanded, e)
            }
            if (!primaryMatch) continue

            if (!e.selective || e.secondaryKeys.isEmpty()) {
                activated += e
                continue
            }

            var hasAny = false
            var hasAll = true
            for (sec in e.secondaryKeys) {
                val expanded = macroExpander.expand(sec).trim()
                val matched = expanded.isNotEmpty() && matchWorldInfoKey(keywords, expanded, e)
                if (matched) hasAny = true else hasAll = false
            }
            val passed = when (e.selectiveLogic) {
                0 -> hasAny      // AND_ANY
                1 -> !hasAny     // NOT_ANY
                2 -> !hasAll     // NOT_ALL
                3 -> hasAll      // AND_ALL
                else -> hasAny
            }
            if (passed) activated += e
        }
        return activated.sortedBy { it.order }
    }

    private fun matchWorldInfoKey(haystack: String, needle: String, entry: WorldInfoEntry): Boolean {
        if (needle.startsWith("/") && needle.length > 2) {
            val lastSlash = needle.lastIndexOf('/')
            if (lastSlash > 0) {
                val pat = needle.substring(1, lastSlash)
                val flags = needle.substring(lastSlash + 1)
                if (flags.all { it in "gimsuy" }) {
                    val opts = mutableSetOf<RegexOption>()
                    if ('i' in flags) opts += RegexOption.IGNORE_CASE
                    if ('m' in flags) opts += RegexOption.MULTILINE
                    if ('s' in flags) opts += RegexOption.DOT_MATCHES_ALL
                    return runCatching {
                        Regex(JsRegexTranslator.toAndroidIcuPattern(pat), opts).containsMatchIn(haystack)
                    }.getOrDefault(false)
                }
            }
        }
        val caseSensitive = entry.caseSensitive ?: false
        val h = if (caseSensitive) haystack else haystack.lowercase()
        val n = if (caseSensitive) needle else needle.lowercase()
        return h.contains(n)
    }

    private fun findCharacter(host: EjsHostDataProvider, query: EjsValue?): EjsCharacterInfo? {
        if (query == null || query === EjsValue.Undefined || query === EjsValue.Null) {
            return host.getCurrentCharacter()
        }
        val chars = host.getCharacters()
        if (query is EjsValue.Num) {
            chars.getOrNull(query.value.toInt())?.let { return it }
        }
        return chars.firstOrNull { matchesNameOrRegex(it.name, query) }
    }

    private fun characterInfoToEjs(c: EjsCharacterInfo): EjsValue.Obj = EjsValue.Obj().apply {
        setProp("name", EjsValue.Str(c.name))
        setProp("description", EjsValue.Str(c.description))
        setProp("personality", EjsValue.Str(c.personality))
        setProp("scenario", EjsValue.Str(c.scenario))
        setProp("first_mes", EjsValue.Str(c.firstMessage))
        setProp("mes_example", EjsValue.Str(c.messageExample))
        setProp("creatorcomment", EjsValue.Str(c.creatorComment))
        setProp("avatar", EjsValue.Str(c.avatar))
        setProp("tags", EjsValue.Arr(c.tags.mapTo(mutableListOf()) { EjsValue.Str(it) }))
        setProp("data", EjsValue.Obj().apply {
            setProp("name", EjsValue.Str(c.name))
            setProp("description", EjsValue.Str(c.description))
            setProp("personality", EjsValue.Str(c.personality))
            setProp("scenario", EjsValue.Str(c.scenario))
            setProp("first_mes", EjsValue.Str(c.firstMessage))
            setProp("mes_example", EjsValue.Str(c.messageExample))
            setProp("creator_notes", EjsValue.Str(c.creatorNotes))
            setProp("system_prompt", EjsValue.Str(c.systemPrompt))
            setProp("post_history_instructions", EjsValue.Str(c.postHistoryInstructions))
            setProp("alternate_greetings", EjsValue.Arr(c.alternateGreetings.mapTo(mutableListOf()) { EjsValue.Str(it) }))
            setProp("depth_prompt", EjsValue.Str(c.depthPrompt))
            setProp("creator", EjsValue.Str(c.creator))
            setProp("extensions", EjsValue.Obj().apply {
                setProp("world", EjsValue.Str(c.worldName))
            })
        })
    }

    private fun characterDefineMap(c: EjsCharacterInfo): Map<String, EjsValue> {
        var example = c.messageExample.trim()
        if (example.startsWith("<START>")) example = example.removePrefix("<START>").trim()
        example = example.replace("<START>", "```\n```")
        if (example.contains("```")) example += "\n```"
        return mapOf(
            "name" to EjsValue.Str(c.name),
            "description" to EjsValue.Str(c.description),
            "personality" to EjsValue.Str(c.personality),
            "scenario" to EjsValue.Str(c.scenario),
            "first_message" to EjsValue.Str(c.firstMessage),
            "message_example" to EjsValue.Str(example),
            "creator_notes" to EjsValue.Str(c.creatorNotes),
            "creatorcomment" to EjsValue.Str(c.creatorComment),
            "system_prompt" to EjsValue.Str(c.systemPrompt),
            "post_history_instructions" to EjsValue.Str(c.postHistoryInstructions),
            "alternate_greetings" to EjsValue.Arr(c.alternateGreetings.mapTo(mutableListOf()) { EjsValue.Str(it) }),
            "depth_prompt" to EjsValue.Str(c.depthPrompt),
            "creator" to EjsValue.Str(c.creator),
        )
    }

    private fun filterMessagesByRole(messages: List<EjsChatMessage>, role: String?): List<EjsChatMessage> {
        if (role.isNullOrBlank() || role == "any") return messages
        return messages.filter {
            when (role) {
                "user" -> it.isUser
                "system" -> it.isSystem
                "assistant" -> !it.isUser && !it.isSystem
                else -> it.role == role
            }
        }
    }

    private fun resolveChatMessagesSlice(all: List<EjsChatMessage>, args: List<EjsValue>): List<EjsChatMessage> {
        val startOrCount = args.getOrNull(0)?.takeUnless { it === EjsValue.Undefined }
            ?.let { EjsValues.toJsNumber(it).toInt() } ?: all.size
        val endOrRole = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }
        val thirdRole = args.getOrNull(2)?.takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }
            ?.let { EjsValues.toJsString(it).lowercase() }

        return when {
            endOrRole == null -> sliceByCount(all, startOrCount)
            endOrRole is EjsValue.Str -> sliceByCount(filterMessagesByRole(all, endOrRole.value.lowercase()), startOrCount)
            else -> {
                val filtered = filterMessagesByRole(all, thirdRole)
                jsSlice(filtered, startOrCount, EjsValues.toJsNumber(endOrRole).toInt())
            }
        }
    }

    private fun sliceByCount(list: List<EjsChatMessage>, count: Int): List<EjsChatMessage> = when {
        count > 0 -> list.take(count)
        count < 0 -> list.takeLast(-count)
        else -> emptyList()
    }

    private fun jsSlice(list: List<EjsChatMessage>, rawStart: Int, rawEnd: Int): List<EjsChatMessage> {
        val len = list.size
        val start = (if (rawStart < 0) len + rawStart else rawStart).coerceIn(0, len)
        val end = (if (rawEnd < 0) len + rawEnd else rawEnd).coerceIn(0, len)
        return if (end <= start) emptyList() else list.subList(start, end)
    }

    private fun processChatMessage(msg: EjsChatMessage, totalCount: Int, ctx: EjsEvaluationContext): String {
        val placement = if (msg.isUser) EjsRegexPlacement.USER_INPUT else EjsRegexPlacement.AI_OUTPUT
        val depth = (totalCount - msg.index - 1).coerceAtLeast(0)
        val regexed = ctx.regexRunner.apply(msg.content, placement, depth = depth, isPrompt = true)
        return ctx.macroExpander.expand(regexed)
    }

    private fun matchesNameOrRegex(candidate: String, query: EjsValue): Boolean = when (query) {
        is EjsValue.RegexVal -> query.compiled.containsMatchIn(candidate)
        else -> {
            val s = EjsValues.toJsString(query)
            candidate == s || candidate.contains(s)
        }
    }

    private fun matchesPattern(content: String, pattern: EjsValue): Boolean = when (pattern) {
        is EjsValue.RegexVal -> pattern.compiled.containsMatchIn(content)
        else -> content.contains(EjsValues.toJsString(pattern))
    }

    companion object {
        private const val MAX_NESTED_EVAL_DEPTH = 16

        private const val DEFAULT_CHAR_TEMPLATE = """<% if (name) { %><<%- name %>>
<% if (system_prompt) { %>System: <%- system_prompt %>
<% } %>name: <%- name %>
<% if (personality) { %>personality: <%- personality %>
<% } %><% if (description) { %>description: <%- description %>
<% } %><% if (message_example) { %>example:
<%- message_example %>
<% } %><% if (depth_prompt) { %>System: <%- depth_prompt %>
<% } %></<%- name %>><% } %>"""

        fun worldInfoEntryToEjs(entry: WorldInfoEntry): EjsValue.Obj = EjsValue.Obj().apply {
            setProp("uid", entry.uid.toIntOrNull()?.let { EjsValue.Num(it.toDouble()) } ?: EjsValue.Str(entry.uid))
            setProp("key", EjsValue.Arr(entry.key.mapTo(mutableListOf()) { EjsValue.Str(it) }))
            setProp("keysecondary", EjsValue.Arr(entry.secondaryKeys.mapTo(mutableListOf()) { EjsValue.Str(it) }))
            setProp("comment", EjsValue.Str(entry.comment))
            setProp("content", EjsValue.Str(entry.content))
            setProp("constant", EjsValue.Bool(entry.constant))
            setProp("selective", EjsValue.Bool(entry.selective))
            setProp("selectiveLogic", EjsValue.Num(entry.selectiveLogic.toDouble()))
            setProp("order", EjsValue.Num(entry.order.toDouble()))
            setProp("position", EjsValue.Num(entry.position.upstreamValue.toDouble()))
            setProp("depth", EjsValue.Num(entry.depth.toDouble()))
            setProp("role", EjsValue.Str(entry.role))
            setProp("disable", EjsValue.Bool(entry.disabled))
            setProp("probability", EjsValue.Num(entry.probability))
            setProp("useProbability", EjsValue.Bool(entry.useProbability))
            setProp("group", EjsValue.Str(entry.group))
            setProp("world", EjsValue.Str(entry.source))
            setProp("outletName", EjsValue.Str(entry.outletName))
            setProp(
                "decorators",
                EjsValue.Arr(
                    (entry.decorators.appliedDecorators + entry.decorators.unknownDecorators)
                        .mapTo(mutableListOf()) { EjsValue.Str(it) },
                ),
            )
        }
    }
}
