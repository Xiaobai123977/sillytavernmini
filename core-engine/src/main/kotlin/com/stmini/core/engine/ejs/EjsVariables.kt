package com.stmini.core.engine.ejs

/**
 * Variable storage scopes matching ST-Prompt-Template's `variables.ts`.
 */
enum class EjsVariableScope(val wireName: String) {
    GLOBAL("global"),
    LOCAL("local"),
    MESSAGE("message"),
    CACHE("cache"),
    INITIAL("initial");

    companion object {
        fun parseOrNull(raw: String?): EjsVariableScope? = when (raw?.trim()?.lowercase()) {
            "global" -> GLOBAL
            "local" -> LOCAL
            "message" -> MESSAGE
            "cache" -> CACHE
            "initial" -> INITIAL
            else -> null
        }
    }
}

/**
 * Filter targeting a specific chat message & swipe for message-scoped variables.
 */
data class EjsMessageVarFilter(
    val role: String? = null,
    val id: Int? = null,
    val swipeId: Int? = null,
)

/**
 * Unified options for `getvar` / `setvar` / `incvar` / `decvar` / `delvar` / `insvar`.
 */
data class EjsVarOptions(
    val scope: EjsVariableScope? = null,
    val inscope: EjsVariableScope? = null,
    val outscope: EjsVariableScope? = null,
    val index: EjsValue? = null,
    val flags: String? = null, // "nx" | "xx" | "n" | "nxs" | "xxs"
    val results: String? = null, // "old" | "new" | "fullcache"
    val defaults: EjsValue = EjsValue.Undefined,
    val merge: Boolean = false,
    val dryRun: Boolean = false,
    val noCache: Boolean = false,
    val clone: Boolean = false,
    val min: Double? = null,
    val max: Double? = null,
    val withMsg: EjsMessageVarFilter? = null,
) {
    companion object {
        fun fromEjsValue(raw: EjsValue?): EjsVarOptions {
            if (raw == null || raw === EjsValue.Undefined || raw === EjsValue.Null) return EjsVarOptions()
            if (raw is EjsValue.Bool) return EjsVarOptions(dryRun = raw.value)
            if (raw is EjsValue.Str) {
                val s = raw.value.trim().lowercase()
                return when (s) {
                    "old", "new", "fullcache" -> EjsVarOptions(results = s)
                    "nx", "xx", "n", "nxs", "xxs" -> EjsVarOptions(flags = s)
                    else -> {
                        val sc = EjsVariableScope.parseOrNull(s)
                        if (sc != null) EjsVarOptions(scope = sc, inscope = sc, outscope = sc)
                        else EjsVarOptions()
                    }
                }
            }
            val obj = raw as? EjsValue.Obj ?: return EjsVarOptions()
            val scope = EjsVariableScope.parseOrNull(obj.getProp("scope").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value })
            val inscope = EjsVariableScope.parseOrNull(obj.getProp("inscope").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value }) ?: scope
            val outscope = EjsVariableScope.parseOrNull(obj.getProp("outscope").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value }) ?: scope
            val indexVal = obj.getProp("index").takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }
            val flags = obj.getProp("flags").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value.lowercase() }
            val results = obj.getProp("results").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value.lowercase() }
            val defaults = obj.getProp("defaults")
            val merge = EjsValues.toTruthy(obj.getProp("merge"))
            val dryRun = EjsValues.toTruthy(obj.getProp("dryRun"))
            val noCache = EjsValues.toTruthy(obj.getProp("noCache"))
            val clone = EjsValues.toTruthy(obj.getProp("clone"))
            val min = obj.getProp("min").takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsNumber(it) }?.takeUnless { it.isNaN() }
            val max = obj.getProp("max").takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsNumber(it) }?.takeUnless { it.isNaN() }
            val withMsg = (obj.getProp("withMsg") as? EjsValue.Obj)?.let { m ->
                EjsMessageVarFilter(
                    role = m.getProp("role").takeIf { it is EjsValue.Str }?.let { (it as EjsValue.Str).value.lowercase() },
                    id = m.getProp("id").takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsNumber(it).toInt() },
                    swipeId = m.getProp("swipe_id").takeUnless { it === EjsValue.Undefined || it === EjsValue.Null }?.let { EjsValues.toJsNumber(it).toInt() },
                )
            }
            return EjsVarOptions(
                scope = scope,
                inscope = inscope,
                outscope = outscope,
                index = indexVal,
                flags = flags,
                results = results,
                defaults = defaults,
                merge = merge,
                dryRun = dryRun,
                noCache = noCache,
                clone = clone,
                min = min,
                max = max,
                withMsg = withMsg,
            )
        }
    }
}

/**
 * Immutable snapshot returned after template evaluation so the host can persist modified scopes.
 */
data class EjsVariableSnapshot(
    val global: EjsValue.Obj,
    val local: EjsValue.Obj,
    val initial: EjsValue.Obj,
    val message: EjsValue.Obj,
    val cache: EjsValue.Obj,
    val modifiedScopes: Set<EjsVariableScope>,
)

/**
 * Multi-scope variable store implementing ST-Prompt-Template's `variables.ts` semantics:
 * `global`, `initial`, `local` (chat), `message` (per-message/swipe), and merged `cache`.
 */
class EjsVariableStore(
    globalVars: EjsValue.Obj = EjsValue.Obj(),
    localVars: EjsValue.Obj = EjsValue.Obj(),
    initialVars: EjsValue.Obj = EjsValue.Obj(),
    messageVars: EjsValue.Obj = EjsValue.Obj(),
    private val chatMessages: List<EjsChatMessage> = emptyList(),
    var isDryRun: Boolean = false,
) {
    val global: EjsValue.Obj = EjsValues.deepClone(globalVars) as EjsValue.Obj
    val local: EjsValue.Obj = EjsValues.deepClone(localVars) as EjsValue.Obj
    val initial: EjsValue.Obj = EjsValues.deepClone(initialVars) as EjsValue.Obj
    val message: EjsValue.Obj = EjsValues.deepClone(messageVars) as EjsValue.Obj
    private val perMessageOverrides = LinkedHashMap<Pair<Int, Int>, EjsValue.Obj>()
    private val modifiedScopes = LinkedHashSet<EjsVariableScope>()

    var cache: EjsValue.Obj = EjsValue.Obj()
        private set
    private var traceId: Int = 0
    private var modifyId: Int = 0
    var activeMessageId: Int = -1
        private set
    var activeSwipeId: Int = 0
        private set

    init {
        for (msg in chatMessages) {
            for ((swId, vars) in msg.variables) {
                perMessageOverrides[msg.index to swId] = EjsValues.deepClone(vars) as EjsValue.Obj
            }
        }
        precache()
    }

    /**
     * Rebuilds the merged cache snapshot in ST-Prompt-Template precedence order:
     * `global` -> `initial` -> `local` -> `message`.
     */
    fun precache(messageId: Int? = null, swipeId: Int? = null): EjsValue.Obj {
        val resolvedMsgId = resolveActiveMessageId(messageId)
        activeMessageId = resolvedMsgId
        activeSwipeId = swipeId ?: chatMessages.getOrNull(resolvedMsgId)?.swipeId ?: 0

        val activeMsgVars = if (resolvedMsgId >= 0) {
            perMessageOverrides[resolvedMsgId to activeSwipeId] ?: message
        } else {
            message
        }

        val merged = EjsValue.Obj()
        assignTopLevel(merged, global)
        assignTopLevel(merged, initial)
        assignTopLevel(merged, local)
        assignTopLevel(merged, activeMsgVars)
        merged.setProp("_trace_id", EjsValue.Num((traceId++).toDouble()))
        merged.setProp("_modify_id", EjsValue.Num(modifyId.toDouble()))
        cache = merged
        return cache
    }

    fun getVariable(key: String?, options: EjsVarOptions = EjsVarOptions()): EjsValue {
        if (options.noCache) precache()
        val scope = options.scope ?: EjsVariableScope.CACHE
        val targetObj = resolveReadTarget(scope, options.withMsg)
            ?: return options.defaults

        val raw = if (options.index != null) {
            val containerVal = readPath(targetObj, key, EjsValue.Str("{}"))
            val parsed = parseIndexedContainer(containerVal)
            EjsStdLib.getPath(parsed, options.index, options.defaults)
        } else {
            readPath(targetObj, key, options.defaults)
        }
        return if (options.clone) EjsValues.deepClone(raw) else raw
    }

    fun hasVariable(key: String?, options: EjsVarOptions = EjsVarOptions()): Boolean {
        val scope = options.scope ?: EjsVariableScope.CACHE
        val targetObj = resolveReadTarget(scope, options.withMsg) ?: return false
        if (key == null) return targetObj.properties.isNotEmpty()
        return EjsStdLib.hasPath(targetObj, EjsValue.Str(key))
    }

    fun setVariable(key: String?, value: EjsValue, options: EjsVarOptions = EjsVarOptions()): EjsValue {
        if (options.noCache) precache()
        if (!options.dryRun && isDryRun) return EjsValue.Undefined

        val targetScope = options.scope ?: EjsVariableScope.MESSAGE
        val flags = options.flags

        if (options.index != null) {
            val idxKey = options.index
            val cacheContainer = parseIndexedContainer(readPath(cache, key, EjsValue.Str("{}")))
            if (flags == "nx" && EjsStdLib.hasPath(cacheContainer, idxKey)) return EjsValue.Undefined
            if (flags == "xx" && !EjsStdLib.hasPath(cacheContainer, idxKey)) return EjsValue.Undefined
            if (flags == "nxs" && getVariable(key, options) !== EjsValue.Undefined) return EjsValue.Undefined
            if (flags == "xxs" && getVariable(key, options) === EjsValue.Undefined) return EjsValue.Undefined

            val oldValue = if (options.results == "old" || options.merge) {
                EjsStdLib.getPath(cacheContainer, idxKey, EjsValue.Undefined)
            } else {
                EjsValue.Undefined
            }
            val newValue = if (options.merge) mergeForSet(oldValue, value) else value

            updateContainer(cacheContainer, idxKey, newValue)
            writePath(cache, key, EjsValue.Str(EjsStdLib.stringifyJson(cacheContainer)))

            if (targetScope != EjsVariableScope.CACHE) {
                val scopeObj = resolveWriteTarget(targetScope, options.withMsg)
                if (scopeObj != null) {
                    val scopeContainer = parseIndexedContainer(readPath(scopeObj, key, EjsValue.Str("{}")))
                    updateContainer(scopeContainer, idxKey, newValue)
                    writePath(scopeObj, key, EjsValue.Str(EjsStdLib.stringifyJson(scopeContainer)))
                    modifiedScopes += targetScope
                }
            }
            bumpModifyId()
            return selectResult(options.results, oldValue, newValue)
        }

        if (flags == "nx" && hasPathOrNotEmpty(cache, key)) return EjsValue.Undefined
        if (flags == "xx" && !hasPathOrNotEmpty(cache, key)) return EjsValue.Undefined
        if (flags == "nxs" && getVariable(key, options.copy(scope = targetScope)) !== EjsValue.Undefined) {
            return EjsValue.Undefined
        }
        if (flags == "xxs" && getVariable(key, options.copy(scope = targetScope)) === EjsValue.Undefined) {
            return EjsValue.Undefined
        }

        val oldValue = if (options.results == "old" || options.merge) {
            readPath(cache, key, EjsValue.Undefined)
        } else {
            EjsValue.Undefined
        }
        val newValue = if (options.merge) mergeForSet(oldValue, value) else value

        writePath(cache, key, EjsValues.deepClone(newValue))
        if (targetScope != EjsVariableScope.CACHE) {
            val scopeObj = resolveWriteTarget(targetScope, options.withMsg)
            if (scopeObj != null) {
                writePath(scopeObj, key, EjsValues.deepClone(newValue))
                modifiedScopes += targetScope
            }
        }
        bumpModifyId()
        return selectResult(options.results, oldValue, newValue)
    }

    fun increaseVariable(key: String, delta: Double = 1.0, options: EjsVarOptions = EjsVarOptions()): EjsValue {
        if (options.noCache) precache()
        val inScope = options.inscope ?: EjsVariableScope.CACHE
        val outScope = options.outscope ?: EjsVariableScope.MESSAGE
        val flags = options.flags

        val allowed = when (flags) {
            "nx" -> !hasPathOrNotEmpty(cache, key)
            "xx" -> hasPathOrNotEmpty(cache, key)
            "nxs" -> getVariable(key, options.copy(scope = inScope, defaults = EjsValue.Undefined)) === EjsValue.Undefined
            "xxs" -> getVariable(key, options.copy(scope = inScope, defaults = EjsValue.Undefined)) !== EjsValue.Undefined
            "n", null -> true
            else -> true
        }
        if (!allowed) return EjsValue.Undefined

        val defaultVal = if (options.defaults === EjsValue.Undefined) EjsValue.Num(0.0) else options.defaults
        val current = getVariable(key, options.copy(scope = inScope, defaults = defaultVal))
        var next = EjsValues.toJsNumber(current).let { if (it.isNaN()) 0.0 else it } + delta
        if (options.min != null) next = maxOf(next, options.min)
        if (options.max != null) next = minOf(next, options.max)

        return setVariable(
            key,
            EjsValue.Num(next),
            options.copy(scope = outScope, flags = "n", merge = false),
        )
    }

    fun decreaseVariable(key: String, delta: Double = 1.0, options: EjsVarOptions = EjsVarOptions()): EjsValue =
        increaseVariable(key, -delta, options)

    fun removeVariable(key: String?, target: EjsValue? = null, options: EjsVarOptions = EjsVarOptions()): EjsValue {
        if (target == null || target === EjsValue.Undefined || target === EjsValue.Null) {
            return setVariable(key, EjsValue.Undefined, options)
        }
        val current = getVariable(key, options)
        return when (current) {
            is EjsValue.Arr -> {
                val clone = EjsValues.deepClone(current) as EjsValue.Arr
                val idx = clone.elements.indexOfFirst { EjsValues.strictEquals(it, target) }
                if (idx != -1) {
                    clone.elements.removeAt(idx)
                    setVariable(key, clone, options)
                } else {
                    EjsValue.Undefined
                }
            }
            is EjsValue.Obj -> {
                val clone = EjsValues.deepClone(current) as EjsValue.Obj
                clone.removeProp(EjsValues.toJsString(target))
                setVariable(key, clone, options)
            }
            is EjsValue.Str -> {
                val sub = EjsValues.toJsString(target)
                val idx = current.value.indexOf(sub)
                if (idx != -1) {
                    val updated = current.value.removeRange(idx, idx + sub.length)
                    setVariable(key, EjsValue.Str(updated), options)
                } else {
                    EjsValue.Undefined
                }
            }
            else -> EjsValue.Undefined
        }
    }

    fun insertVariable(
        key: String?,
        value: EjsValue,
        index: EjsValue? = null,
        options: EjsVarOptions = EjsVarOptions(),
    ): EjsValue {
        val current = getVariable(key, options)
        return when (current) {
            is EjsValue.Arr -> {
                val clone = EjsValues.deepClone(current) as EjsValue.Arr
                if (index == null || index === EjsValue.Undefined || index === EjsValue.Null) {
                    clone.elements.add(value)
                } else {
                    val rawIdx = EjsValues.toJsNumber(index).toInt()
                    val pos = (if (rawIdx < 0) clone.elements.size + rawIdx else rawIdx).coerceIn(0, clone.elements.size)
                    clone.elements.add(pos, value)
                }
                setVariable(key, clone, options)
            }
            is EjsValue.Obj -> {
                if (index == null || index === EjsValue.Undefined || index === EjsValue.Null) return EjsValue.Undefined
                val propKey = EjsValues.toJsString(index)
                val exists = current.hasOwn(propKey)
                if (options.flags?.contains("nx") == true && exists) return EjsValue.Undefined
                if (options.flags?.contains("xx") == true && !exists) return EjsValue.Undefined
                val clone = EjsValues.deepClone(current) as EjsValue.Obj
                clone.setProp(propKey, value)
                setVariable(key, clone, options)
            }
            is EjsValue.Str -> {
                val insertStr = EjsValues.toJsString(value)
                val updated = when {
                    index == null || index === EjsValue.Undefined || index === EjsValue.Null -> current.value + insertStr
                    index is EjsValue.Str -> {
                        val pos = current.value.indexOf(index.value)
                        if (pos != -1) {
                            current.value.substring(0, pos) + insertStr + current.value.substring(pos)
                        } else {
                            current.value
                        }
                    }
                    else -> {
                        val rawIdx = EjsValues.toJsNumber(index).toInt()
                        val pos = (if (rawIdx < 0) current.value.length + rawIdx else rawIdx).coerceIn(0, current.value.length)
                        current.value.substring(0, pos) + insertStr + current.value.substring(pos)
                    }
                }
                setVariable(key, EjsValue.Str(updated), options)
            }
            else -> EjsValue.Undefined
        }
    }

    fun patchVariables(key: String?, change: EjsValue, options: EjsVarOptions = EjsVarOptions()): EjsValue {
        val doc = getVariable(key, options)
        val base = if (doc === EjsValue.Undefined || doc === EjsValue.Null) EjsValue.Obj() else doc
        val patched = EjsJsonPatch.applyJsonPatch(base, change)
        return setVariable(key, patched, options)
    }

    fun findPreviousMessageVariables(messageId: Int? = null, key: String? = null): EjsValue {
        val limit = (messageId ?: chatMessages.size).coerceIn(0, chatMessages.size)
        for (i in limit - 1 downTo 0) {
            val msg = chatMessages[i]
            val vars = perMessageOverrides[msg.index to msg.swipeId] ?: msg.variables[msg.swipeId] ?: continue
            if (key == null) return vars
            val found = readPath(vars, key, EjsValue.Undefined)
            if (found !== EjsValue.Undefined && found !== EjsValue.Null) return vars
        }
        return initial
    }

    fun resetInitialVariables(merged: EjsValue.Obj) {
        initial.properties.clear()
        for ((k, v) in merged.properties) {
            initial.setProp(k, EjsValues.deepClone(v))
        }
        modifiedScopes += EjsVariableScope.INITIAL
        precache(activeMessageId.takeIf { it >= 0 }, activeSwipeId)
    }

    fun snapshot(): EjsVariableSnapshot = EjsVariableSnapshot(
        global = EjsValues.deepClone(global) as EjsValue.Obj,
        local = EjsValues.deepClone(local) as EjsValue.Obj,
        initial = EjsValues.deepClone(initial) as EjsValue.Obj,
        message = EjsValues.deepClone(message) as EjsValue.Obj,
        cache = EjsValues.deepClone(cache) as EjsValue.Obj,
        modifiedScopes = modifiedScopes.toSet(),
    )

    private fun resolveActiveMessageId(requested: Int?): Int {
        if (chatMessages.isEmpty()) return -1
        var id = requested ?: (chatMessages.size - 1)
        if (id < 0) id += chatMessages.size
        if (id >= chatMessages.size) id = chatMessages.size - 1
        return id.coerceAtLeast(-1)
    }

    private fun resolveReadTarget(scope: EjsVariableScope, filter: EjsMessageVarFilter?): EjsValue.Obj? = when (scope) {
        EjsVariableScope.GLOBAL -> global
        EjsVariableScope.LOCAL -> local
        EjsVariableScope.INITIAL -> initial
        EjsVariableScope.CACHE -> cache
        EjsVariableScope.MESSAGE -> {
            if (filter != null) {
                val pair = evalMessageFilter(filter, getter = true) ?: return null
                perMessageOverrides[pair]
            } else {
                if (activeMessageId >= 0) perMessageOverrides[activeMessageId to activeSwipeId] ?: message else message
            }
        }
    }

    private fun resolveWriteTarget(scope: EjsVariableScope, filter: EjsMessageVarFilter?): EjsValue.Obj? = when (scope) {
        EjsVariableScope.GLOBAL -> global
        EjsVariableScope.LOCAL -> local
        EjsVariableScope.INITIAL -> initial
        EjsVariableScope.CACHE -> cache
        EjsVariableScope.MESSAGE -> {
            if (filter != null) {
                val pair = evalMessageFilter(filter, getter = false) ?: return null
                perMessageOverrides.getOrPut(pair) { EjsValue.Obj() }
            } else {
                if (activeMessageId >= 0) {
                    perMessageOverrides.getOrPut(activeMessageId to activeSwipeId) { message }
                } else {
                    message
                }
            }
        }
    }

    private fun evalMessageFilter(filter: EjsMessageVarFilter, getter: Boolean): Pair<Int, Int>? {
        if (chatMessages.isEmpty()) return null
        val msgIdx = when {
            filter.id != null -> if (filter.id >= 0) filter.id else chatMessages.size + filter.id
            filter.role != null -> chatMessages.indexOfLast { msg ->
                val roleMatch = when (filter.role) {
                    "any" -> true
                    "system" -> msg.isSystem
                    "user" -> msg.isUser
                    "assistant" -> !msg.isSystem && !msg.isUser
                    else -> msg.role == filter.role
                }
                roleMatch && (!getter || perMessageOverrides.containsKey(msg.index to msg.swipeId))
            }
            else -> chatMessages.indexOfLast { msg ->
                !getter || perMessageOverrides.containsKey(msg.index to msg.swipeId)
            }
        }
        if (msgIdx !in chatMessages.indices) return null
        val msg = chatMessages[msgIdx]
        var swId = filter.swipeId ?: msg.swipeId
        if (swId < 0) swId += msg.swipeCount
        return msg.index to swId.coerceAtLeast(0)
    }

    private fun assignTopLevel(dest: EjsValue.Obj, src: EjsValue.Obj) {
        for ((k, v) in src.snapshotProperties()) {
            dest.setProp(k, EjsValues.deepClone(v))
        }
    }

    private fun readPath(target: EjsValue.Obj, key: String?, defaultVal: EjsValue): EjsValue =
        if (key == null) target else EjsStdLib.getPath(target, EjsValue.Str(key), defaultVal)

    private fun writePath(target: EjsValue.Obj, key: String?, value: EjsValue) {
        if (key == null) {
            if (value === EjsValue.Undefined) {
                target.properties.clear()
            } else if (value is EjsValue.Obj) {
                for ((k, v) in value.snapshotProperties()) target.setProp(k, v)
            }
        } else if (value === EjsValue.Undefined) {
            EjsStdLib.unsetPath(target, EjsValue.Str(key))
        } else {
            EjsStdLib.setPath(target, EjsValue.Str(key), value)
        }
    }

    private fun hasPathOrNotEmpty(target: EjsValue.Obj, key: String?): Boolean =
        if (key == null) target.properties.isNotEmpty() else EjsStdLib.hasPath(target, EjsValue.Str(key))

    private fun parseIndexedContainer(value: EjsValue): EjsValue = when (value) {
        is EjsValue.Obj, is EjsValue.Arr -> EjsValues.deepClone(value)
        is EjsValue.Str -> {
            val s = value.value.trim()
            if (s.isEmpty()) EjsValue.Obj()
            else runCatching { EjsJsonPatch.parseJsonLenient(s) }.getOrElse { EjsValue.Obj() }
        }
        else -> EjsValue.Obj()
    }

    private fun updateContainer(container: EjsValue, indexKey: EjsValue, value: EjsValue) {
        if (value === EjsValue.Undefined) {
            EjsStdLib.unsetPath(container, indexKey)
        } else {
            EjsStdLib.setPath(container, indexKey, value)
        }
    }

    private fun mergeForSet(oldValue: EjsValue, newValue: EjsValue): EjsValue {
        if ((oldValue === EjsValue.Undefined || oldValue is EjsValue.Arr) && newValue is EjsValue.Arr) {
            val out = mutableListOf<EjsValue>()
            if (oldValue is EjsValue.Arr) out.addAll(oldValue.elements.map { EjsValues.deepClone(it) })
            out.addAll(newValue.elements.map { EjsValues.deepClone(it) })
            return EjsValue.Arr(out)
        }
        val base = if (oldValue is EjsValue.Obj) EjsValues.deepClone(oldValue) else EjsValue.Obj()
        return EjsStdLib.mergeValues(base, newValue, replaceArrays = true)
    }

    private fun selectResult(results: String?, oldValue: EjsValue, newValue: EjsValue): EjsValue = when (results) {
        "old" -> oldValue
        "fullcache" -> cache
        else -> newValue
    }

    private fun bumpModifyId() {
        modifyId++
        cache.setProp("_modify_id", EjsValue.Num(modifyId.toDouble()))
    }
}
