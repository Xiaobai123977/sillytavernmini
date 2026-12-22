package com.stmini.core.engine.stscript

import java.util.concurrent.atomic.AtomicBoolean

class StscriptScope(val parent: StscriptScope? = null) {
    private val values = linkedMapOf<String, String>()
    var pipe: String = parent?.pipe ?: ""

    fun let(name: String, value: String) {
        require(name.isNotBlank()) { "Variable name cannot be blank" }
        if (values.containsKey(name)) throw IllegalStateException("Variable already exists: $name")
        values[name] = value
    }

    fun varValue(name: String): String? = values[name] ?: parent?.varValue(name)
    fun contains(name: String): Boolean = values.containsKey(name) || parent?.contains(name) == true
    fun set(name: String, value: String): Boolean {
        if (values.containsKey(name)) { values[name] = value; return true }
        if (parent?.set(name, value) == true) return true
        return false
    }
    fun setOrLet(name: String, value: String) { if (!set(name, value)) values[name] = value }
    fun snapshot(): Map<String, String> = (parent?.snapshot().orEmpty() + values).toMap()
}

class StscriptAbortController {
    private val aborted = AtomicBoolean(false)
    @Volatile var reason: String = "No reason."
        private set
    val isAborted: Boolean get() = aborted.get()
    fun abort(reason: String = "No reason.") { this.reason = reason; aborted.set(true) }
    fun check() { if (isAborted) throw StscriptAbortException(reason) }
}
class StscriptAbortException(reason: String) : RuntimeException(reason)

class StscriptBreakController {
    @Volatile var isBreak: Boolean = false
        private set
    @Volatile var value: String? = null
        private set
    fun breakWith(value: String? = null) { this.value = value; isBreak = true }
    fun reset() { value = null; isBreak = false }
}

data class StscriptClosureResult(val value: String?, val returned: Boolean = false, val broke: Boolean = false)

class StscriptClosure(
    val program: StscriptProgram,
    val argumentNames: List<String> = emptyList(),
    val argumentDefaults: Map<String, StscriptValue> = emptyMap(),
) {
    internal var capturedScope: StscriptScope? = null
    fun capture(scope: StscriptScope): StscriptClosure { capturedScope = scope; return this }
    override fun toString(): String = "[Closure]"
}
