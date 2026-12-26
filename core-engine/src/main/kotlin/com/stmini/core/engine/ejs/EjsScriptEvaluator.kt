package com.stmini.core.engine.ejs

import kotlin.math.pow

/**
 * Lexical scope frame for the EJS JS-subset interpreter.
 * Supports `var` (function-scoped), `let`/`const` (block-scoped), and optional backing [EjsValue.Obj]
 * for top-level `with(context)` semantics.
 */
class EjsEnvironment(
    val parent: EjsEnvironment? = null,
    val isFunctionScope: Boolean = false,
    val backingObject: EjsValue.Obj? = null,
) {
    private data class Binding(var value: EjsValue, val isConst: Boolean)

    private val bindings = LinkedHashMap<String, Binding>()

    fun defineVar(name: String, value: EjsValue) {
        val fnScope = nearestFunctionScope()
        if (fnScope.backingObject != null && name !in fnScope.bindings) {
            fnScope.bindings[name] = Binding(value, isConst = false)
            fnScope.backingObject.setProp(name, value)
        } else {
            fnScope.bindings[name] = Binding(value, isConst = false)
        }
    }

    fun defineLet(name: String, value: EjsValue) {
        bindings[name] = Binding(value, isConst = false)
    }

    fun defineConst(name: String, value: EjsValue) {
        bindings[name] = Binding(value, isConst = true)
    }

    fun has(name: String): Boolean {
        var cur: EjsEnvironment? = this
        while (cur != null) {
            if (name in cur.bindings) return true
            if (cur.backingObject?.hasOwn(name) == true) return true
            cur = cur.parent
        }
        return false
    }

    fun get(name: String): EjsValue {
        var cur: EjsEnvironment? = this
        while (cur != null) {
            cur.bindings[name]?.let { return it.value }
            if (cur.backingObject?.hasOwn(name) == true) {
                return cur.backingObject.getProp(name)
            }
            cur = cur.parent
        }
        throw EjsRuntimeException("ReferenceError: $name is not defined")
    }

    fun set(name: String, value: EjsValue) {
        var cur: EjsEnvironment? = this
        while (cur != null) {
            val binding = cur.bindings[name]
            if (binding != null) {
                if (binding.isConst) {
                    throw EjsRuntimeException("TypeError: Assignment to constant variable '$name'")
                }
                binding.value = value
                if (cur.backingObject != null && cur.backingObject.hasOwn(name)) {
                    cur.backingObject.setProp(name, value)
                }
                return
            }
            if (cur.backingObject?.hasOwn(name) == true) {
                cur.backingObject.setProp(name, value)
                return
            }
            cur = cur.parent
        }
        // Sloppy mode assignment creates binding on root scope
        val root = rootScope()
        root.bindings[name] = Binding(value, isConst = false)
        root.backingObject?.setProp(name, value)
    }

    fun delete(name: String): Boolean {
        var cur: EjsEnvironment? = this
        while (cur != null) {
            if (name in cur.bindings) {
                cur.bindings.remove(name)
                cur.backingObject?.removeProp(name)
                return true
            }
            if (cur.backingObject?.hasOwn(name) == true) {
                cur.backingObject.removeProp(name)
                return true
            }
            cur = cur.parent
        }
        return true
    }

    private fun nearestFunctionScope(): EjsEnvironment {
        var cur = this
        while (!cur.isFunctionScope && cur.parent != null) {
            cur = cur.parent!!
        }
        return cur
    }

    private fun rootScope(): EjsEnvironment {
        var cur = this
        while (cur.parent != null) cur = cur.parent!!
        return cur
    }
}

/**
 * Pure-Kotlin tree-walking evaluator for the EJS JavaScript subset.
 * Enforces deterministic step limits ([EjsOptions.maxSteps]), call stack depth limits
 * ([EjsOptions.maxCallDepth]), and output buffer limits ([EjsOptions.maxOutputLength]).
 */
class EjsScriptEvaluator(
    val options: EjsOptions,
    val rootEnv: EjsEnvironment,
    val defaultThis: EjsValue = EjsValue.Obj(),
) {
    private sealed class Signal : RuntimeException(null, null, false, false) {
        data object Break : Signal()
        data object Continue : Signal()
        class Return(val value: EjsValue) : Signal()
        class JsThrow(val value: EjsValue) : Signal()
    }

    private val output = StringBuilder()
    private val escaper: (String) -> String = options.resolveEscaper()
    private var callDepth = 0
    private var compiledTemplate: EjsCompiledTemplate? = null

    var stepsExecuted: Int = 0
        private set

    fun evaluateProgram(program: EjsProgram, template: EjsCompiledTemplate? = null): String {
        compiledTemplate = template
        val execEnv = EjsEnvironment(parent = rootEnv, isFunctionScope = true)
        installTemplateOutputHelpers(execEnv)

        return try {
            hoistDeclarations(program.statements, execEnv)
            for (stmt in program.statements) {
                execStmt(stmt, execEnv, defaultThis)
            }
            output.toString()
        } catch (ret: Signal.Return) {
            output.toString()
        } catch (thrown: Signal.JsThrow) {
            val msg = when (val v = thrown.value) {
                is EjsValue.Obj -> {
                    val m = v.getProp("message")
                    val n = v.getProp("name")
                    if (m !== EjsValue.Undefined) "${EjsValues.toJsString(n)}: ${EjsValues.toJsString(m)}"
                    else EjsValues.toJsString(v)
                }
                else -> EjsValues.toJsString(v)
            }
            throw wrapError(EjsRuntimeException("Uncaught $msg"), null)
        } catch (e: EjsException) {
            throw wrapError(e, e.line)
        }
    }

    fun appendOutput(value: EjsValue) {
        if (value === EjsValue.Undefined || value === EjsValue.Null) return
        val s = EjsValues.toJsString(value)
        if (output.length + s.length > options.maxOutputLength) {
            throw EjsLimitExceededException("EJS output exceeded maximum length (${options.maxOutputLength} chars)")
        }
        output.append(s)
    }

    fun invokeFunction(
        fn: EjsValue.Func,
        thisArg: EjsValue,
        args: List<EjsValue>,
        line: Int = 1,
    ): EjsValue {
        tick(line)
        if (callDepth >= options.maxCallDepth) {
            throw wrapError(
                EjsLimitExceededException("Maximum call stack depth (${options.maxCallDepth}) exceeded"),
                line,
            )
        }
        callDepth++
        try {
            return when (fn) {
                is EjsValue.NativeFunc -> fn.impl(thisArg, args, this)
                is EjsValue.UserFunc -> {
                    val callEnv = EjsEnvironment(parent = fn.closure, isFunctionScope = true)
                    val effectiveThis = if (fn.isArrow) (fn.boundThis ?: thisArg) else thisArg
                    if (!fn.isArrow) {
                        callEnv.defineConst("arguments", EjsValue.Arr(args.toMutableList()))
                    }
                    bindParameters(fn.params, args, callEnv, effectiveThis)
                    when (val body = fn.body) {
                        is EjsFuncBody.Expr -> evalExpr(body.expression, callEnv, effectiveThis)
                        is EjsFuncBody.Block -> {
                            hoistDeclarations(body.statements, callEnv)
                            try {
                                for (stmt in body.statements) {
                                    execStmt(stmt, callEnv, effectiveThis)
                                }
                                EjsValue.Undefined
                            } catch (ret: Signal.Return) {
                                ret.value
                            }
                        }
                    }
                }
            }
        } finally {
            callDepth--
        }
    }

    private fun installTemplateOutputHelpers(env: EjsEnvironment) {
        val appendFn = EjsValue.NativeFunc("__append") { _, args, _ ->
            for (arg in args) appendOutput(arg)
            EjsValue.Undefined
        }
        env.defineConst("__append", appendFn)
        env.defineConst("__escape", EjsValue.NativeFunc("__escape") { _, args, _ ->
            val v = args.firstOrNull() ?: EjsValue.Undefined
            if (v === EjsValue.Undefined || v === EjsValue.Null) EjsValue.Undefined
            else EjsValue.Str(escaper(EjsValues.toJsString(v)))
        })
        if (options.outputFunctionName.isNotBlank()) {
            env.defineConst(options.outputFunctionName, appendFn)
        }
    }

    private fun hoistDeclarations(statements: List<EjsStmt>, env: EjsEnvironment) {
        for (stmt in statements) {
            hoistStmt(stmt, env)
        }
    }

    private fun hoistStmt(stmt: EjsStmt, env: EjsEnvironment) {
        when (stmt) {
            is EjsStmt.FuncDecl -> {
                val fn = EjsValue.UserFunc(
                    name = stmt.name,
                    params = stmt.params,
                    body = EjsFuncBody.Block(stmt.body),
                    closure = env,
                    isArrow = false,
                )
                env.defineVar(stmt.name, fn)
            }
            is EjsStmt.VarDecl -> {
                if (stmt.kind == EjsVarKind.VAR) {
                    for (decl in stmt.declarators) {
                        hoistPatternNames(decl.pattern, env)
                    }
                }
            }
            is EjsStmt.Block -> stmt.statements.forEach { hoistStmt(it, env) }
            is EjsStmt.If -> {
                hoistStmt(stmt.thenBranch, env)
                stmt.elseBranch?.let { hoistStmt(it, env) }
            }
            is EjsStmt.While -> hoistStmt(stmt.body, env)
            is EjsStmt.DoWhile -> hoistStmt(stmt.body, env)
            is EjsStmt.For -> {
                stmt.init?.let { hoistStmt(it, env) }
                hoistStmt(stmt.body, env)
            }
            is EjsStmt.ForOf -> {
                if (stmt.varKind == EjsVarKind.VAR) hoistPatternNames(stmt.target, env)
                hoistStmt(stmt.body, env)
            }
            is EjsStmt.ForIn -> {
                if (stmt.varKind == EjsVarKind.VAR) hoistPatternNames(stmt.target, env)
                hoistStmt(stmt.body, env)
            }
            is EjsStmt.Switch -> stmt.cases.forEach { c -> c.consequent.forEach { hoistStmt(it, env) } }
            is EjsStmt.Try -> {
                hoistStmt(stmt.tryBlock, env)
                stmt.catchBlock?.let { hoistStmt(it, env) }
                stmt.finallyBlock?.let { hoistStmt(it, env) }
            }
            else -> Unit
        }
    }

    private fun hoistPatternNames(pattern: EjsPattern, env: EjsEnvironment) {
        when (pattern) {
            is EjsPattern.Ident -> if (!env.has(pattern.name)) env.defineVar(pattern.name, EjsValue.Undefined)
            is EjsPattern.ArrayPat -> {
                for (el in pattern.elements) if (el != null) hoistPatternNames(el.pattern, env)
                pattern.rest?.let { hoistPatternNames(it, env) }
            }
            is EjsPattern.ObjectPat -> {
                for (p in pattern.properties) hoistPatternNames(p.pattern, env)
                pattern.rest?.let { if (!env.has(it)) env.defineVar(it, EjsValue.Undefined) }
            }
        }
    }

    private fun execStmt(stmt: EjsStmt, env: EjsEnvironment, thisArg: EjsValue) {
        tick(stmt.line)
        when (stmt) {
            is EjsStmt.Empty -> Unit
            is EjsStmt.ExprStmt -> evalExpr(stmt.expr, env, thisArg)
            is EjsStmt.Block -> {
                val blockEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                for (s in stmt.statements) execStmt(s, blockEnv, thisArg)
            }
            is EjsStmt.VarDecl -> {
                for (decl in stmt.declarators) {
                    val value = decl.initializer?.let { evalExpr(it, env, thisArg) } ?: EjsValue.Undefined
                    bindPattern(decl.pattern, value, stmt.kind, env, thisArg)
                }
            }
            is EjsStmt.If -> {
                if (EjsValues.toTruthy(evalExpr(stmt.condition, env, thisArg))) {
                    execStmt(stmt.thenBranch, env, thisArg)
                } else if (stmt.elseBranch != null) {
                    execStmt(stmt.elseBranch, env, thisArg)
                }
            }
            is EjsStmt.While -> {
                while (EjsValues.toTruthy(evalExpr(stmt.condition, env, thisArg))) {
                    tick(stmt.line)
                    try {
                        execStmt(stmt.body, env, thisArg)
                    } catch (_: Signal.Continue) {
                        continue
                    } catch (_: Signal.Break) {
                        break
                    }
                }
            }
            is EjsStmt.DoWhile -> {
                do {
                    tick(stmt.line)
                    try {
                        execStmt(stmt.body, env, thisArg)
                    } catch (_: Signal.Continue) {
                        // proceed to condition
                    } catch (_: Signal.Break) {
                        break
                    }
                } while (EjsValues.toTruthy(evalExpr(stmt.condition, env, thisArg)))
            }
            is EjsStmt.For -> {
                val loopEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                stmt.init?.let { execStmt(it, loopEnv, thisArg) }
                while (stmt.condition == null || EjsValues.toTruthy(evalExpr(stmt.condition, loopEnv, thisArg))) {
                    tick(stmt.line)
                    try {
                        execStmt(stmt.body, loopEnv, thisArg)
                    } catch (_: Signal.Continue) {
                        // run update
                    } catch (_: Signal.Break) {
                        break
                    }
                    stmt.update?.let { evalExpr(it, loopEnv, thisArg) }
                }
            }
            is EjsStmt.ForOf -> {
                val iterable = evalExpr(stmt.iterable, env, thisArg)
                val items = EjsStdLib.iterableToList(iterable)
                for (item in items) {
                    tick(stmt.line)
                    val iterEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                    if (stmt.varKind != null) {
                        bindPattern(stmt.target, item, stmt.varKind, iterEnv, thisArg)
                    } else {
                        assignPattern(stmt.target, item, iterEnv, thisArg)
                    }
                    try {
                        execStmt(stmt.body, iterEnv, thisArg)
                    } catch (_: Signal.Continue) {
                        continue
                    } catch (_: Signal.Break) {
                        break
                    }
                }
            }
            is EjsStmt.ForIn -> {
                val obj = evalExpr(stmt.obj, env, thisArg)
                val keys = when (obj) {
                    is EjsValue.Obj -> obj.allKeys()
                    is EjsValue.Arr -> obj.elements.indices.map { it.toString() }
                    is EjsValue.Str -> obj.value.indices.map { it.toString() }
                    else -> emptyList()
                }
                for (k in keys) {
                    tick(stmt.line)
                    val iterEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                    if (stmt.varKind != null) {
                        bindPattern(stmt.target, EjsValue.Str(k), stmt.varKind, iterEnv, thisArg)
                    } else {
                        assignPattern(stmt.target, EjsValue.Str(k), iterEnv, thisArg)
                    }
                    try {
                        execStmt(stmt.body, iterEnv, thisArg)
                    } catch (_: Signal.Continue) {
                        continue
                    } catch (_: Signal.Break) {
                        break
                    }
                }
            }
            is EjsStmt.Switch -> {
                val disc = evalExpr(stmt.discriminant, env, thisArg)
                val switchEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                var matchedIdx = -1
                var defaultIdx = -1
                for (i in stmt.cases.indices) {
                    val test = stmt.cases[i].test
                    if (test == null) {
                        defaultIdx = i
                    } else if (EjsValues.strictEquals(disc, evalExpr(test, switchEnv, thisArg))) {
                        matchedIdx = i
                        break
                    }
                }
                val startIdx = if (matchedIdx != -1) matchedIdx else defaultIdx
                if (startIdx != -1) {
                    try {
                        for (i in startIdx until stmt.cases.size) {
                            for (s in stmt.cases[i].consequent) {
                                execStmt(s, switchEnv, thisArg)
                            }
                        }
                    } catch (_: Signal.Break) {
                        // exit switch
                    }
                }
            }
            is EjsStmt.Break -> throw Signal.Break
            is EjsStmt.Continue -> throw Signal.Continue
            is EjsStmt.Return -> throw Signal.Return(stmt.value?.let { evalExpr(it, env, thisArg) } ?: EjsValue.Undefined)
            is EjsStmt.Throw -> throw Signal.JsThrow(evalExpr(stmt.value, env, thisArg))
            is EjsStmt.Try -> {
                var pendingSignal: Throwable? = null
                try {
                    execStmt(stmt.tryBlock, env, thisArg)
                } catch (e: Signal.JsThrow) {
                    if (stmt.catchBlock != null) {
                        val catchEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                        stmt.catchParam?.let { bindPattern(it, e.value, EjsVarKind.LET, catchEnv, thisArg) }
                        try {
                            execStmt(stmt.catchBlock, catchEnv, thisArg)
                        } catch (inner: Throwable) {
                            pendingSignal = inner
                        }
                    } else {
                        pendingSignal = e
                    }
                } catch (e: EjsRuntimeException) {
                    if (e is EjsLimitExceededException) throw e
                    if (stmt.catchBlock != null) {
                        val catchEnv = EjsEnvironment(parent = env, isFunctionScope = false)
                        val errObj = EjsValue.Obj().apply {
                            setProp("name", EjsValue.Str("Error"))
                            setProp("message", EjsValue.Str(e.rawMessage))
                        }
                        stmt.catchParam?.let { bindPattern(it, errObj, EjsVarKind.LET, catchEnv, thisArg) }
                        try {
                            execStmt(stmt.catchBlock, catchEnv, thisArg)
                        } catch (inner: Throwable) {
                            pendingSignal = inner
                        }
                    } else {
                        pendingSignal = e
                    }
                } catch (s: Signal) {
                    pendingSignal = s
                } finally {
                    if (stmt.finallyBlock != null) {
                        execStmt(stmt.finallyBlock, env, thisArg)
                    }
                }
                if (pendingSignal != null) throw pendingSignal
            }
            is EjsStmt.FuncDecl -> {
                val fn = EjsValue.UserFunc(
                    name = stmt.name,
                    params = stmt.params,
                    body = EjsFuncBody.Block(stmt.body),
                    closure = env,
                    isArrow = false,
                )
                env.defineVar(stmt.name, fn)
            }
        }
    }

    private fun evalExpr(expr: EjsExpr, env: EjsEnvironment, thisArg: EjsValue): EjsValue {
        tick(expr.line)
        return when (expr) {
            is EjsExpr.Literal -> expr.value
            is EjsExpr.Ident -> try {
                env.get(expr.name)
            } catch (e: EjsRuntimeException) {
                throw wrapError(e, expr.line)
            }
            is EjsExpr.This -> thisArg
            is EjsExpr.RegexLit -> EjsValue.RegexVal(expr.pattern, expr.flags)
            is EjsExpr.TemplateLit -> {
                val sb = StringBuilder()
                for (i in expr.quasis.indices) {
                    sb.append(expr.quasis[i])
                    if (i < expr.expressions.size) {
                        sb.append(EjsValues.toJsString(evalExpr(expr.expressions[i], env, thisArg)))
                    }
                }
                EjsValue.Str(sb.toString())
            }
            is EjsExpr.ArrayLit -> {
                val out = mutableListOf<EjsValue>()
                for (item in expr.elements) {
                    val v = evalExpr(item.expr, env, thisArg)
                    if (item.isSpread) {
                        out.addAll(EjsStdLib.iterableToList(v))
                    } else {
                        out += v
                    }
                }
                EjsValue.Arr(out)
            }
            is EjsExpr.ObjectLit -> {
                val obj = EjsValue.Obj()
                for (entry in expr.entries) {
                    when (entry) {
                        is EjsExpr.ObjectLit.ObjectEntry.Spread -> {
                            val src = evalExpr(entry.expr, env, thisArg)
                            if (src is EjsValue.Obj) {
                                for ((k, v) in src.snapshotProperties()) obj.setProp(k, v)
                            } else if (src is EjsValue.Arr) {
                                src.elements.forEachIndexed { i, v -> obj.setProp(i.toString(), v) }
                            }
                        }
                        is EjsExpr.ObjectLit.ObjectEntry.Prop -> {
                            val k = entry.staticKey ?: EjsValues.toJsString(evalExpr(entry.keyExpr!!, env, thisArg))
                            obj.setProp(k, evalExpr(entry.value, env, thisArg))
                        }
                    }
                }
                obj
            }
            is EjsExpr.Unary -> evalUnary(expr, env, thisArg)
            is EjsExpr.Update -> evalUpdate(expr, env, thisArg)
            is EjsExpr.Binary -> evalBinary(expr, env, thisArg)
            is EjsExpr.Logical -> evalLogical(expr, env, thisArg)
            is EjsExpr.Conditional -> {
                if (EjsValues.toTruthy(evalExpr(expr.test, env, thisArg))) {
                    evalExpr(expr.consequent, env, thisArg)
                } else {
                    evalExpr(expr.alternate, env, thisArg)
                }
            }
            is EjsExpr.Assign -> evalAssign(expr, env, thisArg)
            is EjsExpr.DestructureAssign -> {
                val v = evalExpr(expr.value, env, thisArg)
                assignPattern(expr.pattern, v, env, thisArg)
                v
            }
            is EjsExpr.Member -> evalChain(expr, env, thisArg).value
            is EjsExpr.Call -> evalChain(expr, env, thisArg).value
            is EjsExpr.New -> evalNew(expr, env, thisArg)
            is EjsExpr.FuncExpr -> EjsValue.UserFunc(
                name = expr.name ?: "",
                params = expr.params,
                body = expr.body,
                closure = env,
                isArrow = expr.isArrow,
                boundThis = if (expr.isArrow) thisArg else null,
            )
            is EjsExpr.Sequence -> {
                var last: EjsValue = EjsValue.Undefined
                for (e in expr.expressions) last = evalExpr(e, env, thisArg)
                last
            }
        }
    }

    private fun evalUnary(expr: EjsExpr.Unary, env: EjsEnvironment, thisArg: EjsValue): EjsValue = when (expr.op) {
        "typeof" -> {
            if (expr.operand is EjsExpr.Ident && !env.has(expr.operand.name)) {
                EjsValue.Str("undefined")
            } else {
                EjsValue.Str(EjsValues.typeOf(evalExpr(expr.operand, env, thisArg)))
            }
        }
        "void" -> {
            evalExpr(expr.operand, env, thisArg)
            EjsValue.Undefined
        }
        "delete" -> {
            when (val target = expr.operand) {
                is EjsExpr.Member -> {
                    val obj = evalExpr(target.obj, env, thisArg)
                    val propKey = target.property ?: EjsValues.toJsString(evalExpr(target.computedExpr!!, env, thisArg))
                    val deleted = when (obj) {
                        is EjsValue.Obj -> { obj.removeProp(propKey); true }
                        is EjsValue.Arr -> {
                            val idx = propKey.toIntOrNull()
                            if (idx != null && idx in obj.elements.indices) obj.elements[idx] = EjsValue.Undefined
                            true
                        }
                        else -> true
                    }
                    EjsValue.Bool(deleted)
                }
                is EjsExpr.Ident -> EjsValue.Bool(env.delete(target.name))
                else -> EjsValue.Bool(true)
            }
        }
        "await" -> evalExpr(expr.operand, env, thisArg)
        "!" -> EjsValue.Bool(!EjsValues.toTruthy(evalExpr(expr.operand, env, thisArg)))
        "-" -> EjsValue.Num(-EjsValues.toJsNumber(evalExpr(expr.operand, env, thisArg)))
        "+" -> EjsValue.Num(EjsValues.toJsNumber(evalExpr(expr.operand, env, thisArg)))
        "~" -> EjsValue.Num(EjsValues.toJsNumber(evalExpr(expr.operand, env, thisArg)).toInt().inv().toDouble())
        else -> throw wrapError(EjsRuntimeException("Unsupported unary operator '${expr.op}'"), expr.line)
    }

    private fun evalUpdate(expr: EjsExpr.Update, env: EjsEnvironment, thisArg: EjsValue): EjsValue {
        val delta = if (expr.op == "++") 1.0 else -1.0
        val current = evalExpr(expr.target, env, thisArg)
        val oldNum = EjsValues.toJsNumber(current)
        val newVal = EjsValue.Num(oldNum + delta)
        writeLValue(expr.target, newVal, env, thisArg)
        return if (expr.prefix) newVal else EjsValue.Num(oldNum)
    }

    private fun evalBinary(expr: EjsExpr.Binary, env: EjsEnvironment, thisArg: EjsValue): EjsValue {
        val left = evalExpr(expr.left, env, thisArg)
        val right = evalExpr(expr.right, env, thisArg)
        return when (expr.op) {
            "+" -> {
                if (left is EjsValue.Str || right is EjsValue.Str) {
                    EjsValue.Str(EjsValues.toJsString(left) + EjsValues.toJsString(right))
                } else {
                    EjsValue.Num(EjsValues.toJsNumber(left) + EjsValues.toJsNumber(right))
                }
            }
            "-" -> EjsValue.Num(EjsValues.toJsNumber(left) - EjsValues.toJsNumber(right))
            "*" -> EjsValue.Num(EjsValues.toJsNumber(left) * EjsValues.toJsNumber(right))
            "/" -> EjsValue.Num(EjsValues.toJsNumber(left) / EjsValues.toJsNumber(right))
            "%" -> EjsValue.Num(EjsValues.toJsNumber(left) % EjsValues.toJsNumber(right))
            "**" -> EjsValue.Num(EjsValues.toJsNumber(left).pow(EjsValues.toJsNumber(right)))
            "===" -> EjsValue.Bool(EjsValues.strictEquals(left, right))
            "!==" -> EjsValue.Bool(!EjsValues.strictEquals(left, right))
            "==" -> EjsValue.Bool(EjsValues.abstractEquals(left, right))
            "!=" -> EjsValue.Bool(!EjsValues.abstractEquals(left, right))
            "<" -> EjsValue.Bool(compareJs(left, right)?.let { it < 0 } ?: false)
            "<=" -> EjsValue.Bool(compareJs(left, right)?.let { it <= 0 } ?: false)
            ">" -> EjsValue.Bool(compareJs(left, right)?.let { it > 0 } ?: false)
            ">=" -> EjsValue.Bool(compareJs(left, right)?.let { it >= 0 } ?: false)
            "in" -> {
                val key = EjsValues.toJsString(left)
                val present = when (right) {
                    is EjsValue.Obj -> right.hasOwn(key)
                    is EjsValue.Arr -> key.toIntOrNull()?.let { it in right.elements.indices } ?: false
                    else -> throw wrapError(EjsRuntimeException("Cannot use 'in' operator to search for '$key'"), expr.line)
                }
                EjsValue.Bool(present)
            }
            "instanceof" -> {
                val ctorName = (right as? EjsValue.Func)?.name
                val matches = when (ctorName) {
                    "Array" -> left is EjsValue.Arr
                    "RegExp" -> left is EjsValue.RegexVal
                    "Date" -> left is EjsValue.DateVal
                    "Set" -> left is EjsValue.SetVal
                    "Map" -> left is EjsValue.MapVal
                    "Object" -> left is EjsValue.Obj || left is EjsValue.Arr
                    "Error", "TypeError", "SyntaxError", "RangeError" -> left is EjsValue.Obj && left.hasOwn("message")
                    else -> false
                }
                EjsValue.Bool(matches)
            }
            "&" -> EjsValue.Num((EjsValues.toJsNumber(left).toInt() and EjsValues.toJsNumber(right).toInt()).toDouble())
            "|" -> EjsValue.Num((EjsValues.toJsNumber(left).toInt() or EjsValues.toJsNumber(right).toInt()).toDouble())
            "^" -> EjsValue.Num((EjsValues.toJsNumber(left).toInt() xor EjsValues.toJsNumber(right).toInt()).toDouble())
            "<<" -> EjsValue.Num((EjsValues.toJsNumber(left).toInt() shl (EjsValues.toJsNumber(right).toInt() and 0x1F)).toDouble())
            ">>" -> EjsValue.Num((EjsValues.toJsNumber(left).toInt() shr (EjsValues.toJsNumber(right).toInt() and 0x1F)).toDouble())
            ">>>" -> EjsValue.Num((EjsValues.toJsNumber(left).toInt() ushr (EjsValues.toJsNumber(right).toInt() and 0x1F)).toUInt().toDouble())
            else -> throw wrapError(EjsRuntimeException("Unsupported binary operator '${expr.op}'"), expr.line)
        }
    }

    private fun compareJs(left: EjsValue, right: EjsValue): Int? {
        if (left is EjsValue.Str && right is EjsValue.Str) {
            return left.value.compareTo(right.value)
        }
        val a = EjsValues.toJsNumber(left)
        val b = EjsValues.toJsNumber(right)
        if (a.isNaN() || b.isNaN()) return null
        return a.compareTo(b)
    }

    private fun evalLogical(expr: EjsExpr.Logical, env: EjsEnvironment, thisArg: EjsValue): EjsValue {
        val left = evalExpr(expr.left, env, thisArg)
        return when (expr.op) {
            "&&" -> if (EjsValues.toTruthy(left)) evalExpr(expr.right, env, thisArg) else left
            "||" -> if (EjsValues.toTruthy(left)) left else evalExpr(expr.right, env, thisArg)
            "??" -> if (left !== EjsValue.Undefined && left !== EjsValue.Null) left else evalExpr(expr.right, env, thisArg)
            else -> left
        }
    }

    private fun evalAssign(expr: EjsExpr.Assign, env: EjsEnvironment, thisArg: EjsValue): EjsValue {
        if (expr.op == "=") {
            val rhs = evalExpr(expr.value, env, thisArg)
            writeLValue(expr.target, rhs, env, thisArg)
            return rhs
        }
        val current = evalExpr(expr.target, env, thisArg)
        val result = when (expr.op) {
            "&&=" -> if (EjsValues.toTruthy(current)) evalExpr(expr.value, env, thisArg) else return current
            "||=" -> if (EjsValues.toTruthy(current)) return current else evalExpr(expr.value, env, thisArg)
            "??=" -> if (current !== EjsValue.Undefined && current !== EjsValue.Null) return current else evalExpr(expr.value, env, thisArg)
            "+=" -> {
                val rhs = evalExpr(expr.value, env, thisArg)
                if (current is EjsValue.Str || rhs is EjsValue.Str) {
                    EjsValue.Str(EjsValues.toJsString(current) + EjsValues.toJsString(rhs))
                } else {
                    EjsValue.Num(EjsValues.toJsNumber(current) + EjsValues.toJsNumber(rhs))
                }
            }
            "-=" -> EjsValue.Num(EjsValues.toJsNumber(current) - EjsValues.toJsNumber(evalExpr(expr.value, env, thisArg)))
            "*=" -> EjsValue.Num(EjsValues.toJsNumber(current) * EjsValues.toJsNumber(evalExpr(expr.value, env, thisArg)))
            "/=" -> EjsValue.Num(EjsValues.toJsNumber(current) / EjsValues.toJsNumber(evalExpr(expr.value, env, thisArg)))
            "%=" -> EjsValue.Num(EjsValues.toJsNumber(current) % EjsValues.toJsNumber(evalExpr(expr.value, env, thisArg)))
            "**=" -> EjsValue.Num(EjsValues.toJsNumber(current).pow(EjsValues.toJsNumber(evalExpr(expr.value, env, thisArg))))
            else -> throw wrapError(EjsRuntimeException("Unsupported assignment operator '${expr.op}'"), expr.line)
        }
        writeLValue(expr.target, result, env, thisArg)
        return result
    }

    private data class ChainResult(
        val receiver: EjsValue,
        val value: EjsValue,
        val shortCircuited: Boolean,
    )

    private fun evalChain(expr: EjsExpr, env: EjsEnvironment, thisArg: EjsValue): ChainResult = when (expr) {
        is EjsExpr.Member -> {
            val base = when (expr.obj) {
                is EjsExpr.Member, is EjsExpr.Call -> evalChain(expr.obj, env, thisArg)
                else -> ChainResult(defaultThis, evalExpr(expr.obj, env, thisArg), shortCircuited = false)
            }
            if (base.shortCircuited) {
                ChainResult(EjsValue.Undefined, EjsValue.Undefined, shortCircuited = true)
            } else {
                val obj = base.value
                if (obj === EjsValue.Undefined || obj === EjsValue.Null) {
                    if (expr.optional) {
                        ChainResult(obj, EjsValue.Undefined, shortCircuited = true)
                    } else {
                        val propDesc = expr.property ?: "..."
                        throw wrapError(
                            EjsRuntimeException("TypeError: Cannot read properties of ${EjsValues.toJsString(obj)} (reading '$propDesc')"),
                            expr.line,
                        )
                    }
                } else {
                    val key = expr.property ?: EjsValues.toJsString(evalExpr(expr.computedExpr!!, env, thisArg))
                    ChainResult(obj, EjsStdLib.getMemberProperty(obj, key, this), shortCircuited = false)
                }
            }
        }
        is EjsExpr.Call -> {
            val calleeRes = when (expr.callee) {
                is EjsExpr.Member, is EjsExpr.Call -> evalChain(expr.callee, env, thisArg)
                else -> ChainResult(defaultThis, evalExpr(expr.callee, env, thisArg), shortCircuited = false)
            }
            if (calleeRes.shortCircuited) {
                ChainResult(EjsValue.Undefined, EjsValue.Undefined, shortCircuited = true)
            } else if ((calleeRes.value === EjsValue.Undefined || calleeRes.value === EjsValue.Null) && expr.optional) {
                ChainResult(calleeRes.receiver, EjsValue.Undefined, shortCircuited = true)
            } else {
                val fn = calleeRes.value as? EjsValue.Func
                    ?: throw wrapError(
                        EjsRuntimeException("TypeError: ${EjsValues.toJsString(calleeRes.value)} is not a function"),
                        expr.line,
                    )
                val evaluatedArgs = mutableListOf<EjsValue>()
                for (arg in expr.args) {
                    val v = evalExpr(arg.expr, env, thisArg)
                    if (arg.isSpread) evaluatedArgs.addAll(EjsStdLib.iterableToList(v))
                    else evaluatedArgs += v
                }
                val result = invokeFunction(fn, calleeRes.receiver, evaluatedArgs, expr.line)
                ChainResult(defaultThis, result, shortCircuited = false)
            }
        }
        else -> ChainResult(defaultThis, evalExpr(expr, env, thisArg), shortCircuited = false)
    }

    private fun evalNew(expr: EjsExpr.New, env: EjsEnvironment, thisArg: EjsValue): EjsValue {
        val callee = evalExpr(expr.callee, env, thisArg) as? EjsValue.Func
            ?: throw wrapError(EjsRuntimeException("TypeError: constructor is not a function"), expr.line)
        val evaluatedArgs = mutableListOf<EjsValue>()
        for (arg in expr.args) {
            val v = evalExpr(arg.expr, env, thisArg)
            if (arg.isSpread) evaluatedArgs.addAll(EjsStdLib.iterableToList(v))
            else evaluatedArgs += v
        }
        val instance = EjsValue.Obj()
        val result = invokeFunction(callee, instance, evaluatedArgs, expr.line)
        return if (result !== EjsValue.Undefined) result else instance
    }

    private fun writeLValue(target: EjsExpr, value: EjsValue, env: EjsEnvironment, thisArg: EjsValue) {
        when (target) {
            is EjsExpr.Ident -> env.set(target.name, value)
            is EjsExpr.Member -> {
                val obj = evalExpr(target.obj, env, thisArg)
                val key = target.property ?: EjsValues.toJsString(evalExpr(target.computedExpr!!, env, thisArg))
                when (obj) {
                    is EjsValue.Obj -> obj.setProp(key, value)
                    is EjsValue.Arr -> {
                        if (key == "length") {
                            val newLen = EjsValues.toJsNumber(value).toInt().coerceAtLeast(0)
                            while (obj.elements.size > newLen) obj.elements.removeAt(obj.elements.lastIndex)
                            while (obj.elements.size < newLen) obj.elements.add(EjsValue.Undefined)
                        } else {
                            val idx = key.toIntOrNull()
                            if (idx != null && idx >= 0) {
                                while (obj.elements.size <= idx) obj.elements.add(EjsValue.Undefined)
                                obj.elements[idx] = value
                            }
                        }
                    }
                    is EjsValue.RegexVal -> {
                        if (key == "lastIndex") obj.lastIndex = EjsValues.toJsNumber(value).toInt().coerceAtLeast(0)
                    }
                    is EjsValue.Func -> obj.properties[key] = value
                    else -> throw wrapError(
                        EjsRuntimeException("Cannot set property '$key' on ${EjsValues.typeOf(obj)}"),
                        target.line,
                    )
                }
            }
            else -> throw wrapError(EjsRuntimeException("Invalid left-hand side in assignment"), target.line)
        }
    }

    private fun bindParameters(
        params: List<EjsParam>,
        args: List<EjsValue>,
        env: EjsEnvironment,
        thisArg: EjsValue,
    ) {
        for (i in params.indices) {
            val param = params[i]
            if (param.isRest) {
                val rest = if (i < args.size) args.subList(i, args.size).toMutableList() else mutableListOf()
                bindPattern(param.pattern, EjsValue.Arr(rest), EjsVarKind.LET, env, thisArg)
                break
            }
            val rawVal = args.getOrElse(i) { EjsValue.Undefined }
            val resolved = if (rawVal === EjsValue.Undefined && param.defaultValue != null) {
                evalExpr(param.defaultValue, env, thisArg)
            } else {
                rawVal
            }
            bindPattern(param.pattern, resolved, EjsVarKind.LET, env, thisArg)
        }
    }

    private fun bindPattern(
        pattern: EjsPattern,
        value: EjsValue,
        kind: EjsVarKind,
        env: EjsEnvironment,
        thisArg: EjsValue,
    ) {
        when (pattern) {
            is EjsPattern.Ident -> when (kind) {
                EjsVarKind.VAR -> env.defineVar(pattern.name, value)
                EjsVarKind.LET -> env.defineLet(pattern.name, value)
                EjsVarKind.CONST -> env.defineConst(pattern.name, value)
            }
            is EjsPattern.ArrayPat -> {
                val items = EjsStdLib.iterableToList(value)
                for (i in pattern.elements.indices) {
                    val el = pattern.elements[i] ?: continue
                    val raw = items.getOrElse(i) { EjsValue.Undefined }
                    val resolved = if (raw === EjsValue.Undefined && el.defaultValue != null) {
                        evalExpr(el.defaultValue, env, thisArg)
                    } else {
                        raw
                    }
                    bindPattern(el.pattern, resolved, kind, env, thisArg)
                }
                pattern.rest?.let { restPat ->
                    val tail = if (pattern.elements.size < items.size) {
                        items.subList(pattern.elements.size, items.size).toMutableList()
                    } else {
                        mutableListOf()
                    }
                    bindPattern(restPat, EjsValue.Arr(tail), kind, env, thisArg)
                }
            }
            is EjsPattern.ObjectPat -> {
                val obj = value as? EjsValue.Obj
                    ?: throw EjsRuntimeException("Cannot destructure non-object value")
                val usedKeys = HashSet<String>()
                for (prop in pattern.properties) {
                    usedKeys += prop.key
                    val raw = obj.getProp(prop.key)
                    val resolved = if (raw === EjsValue.Undefined && prop.defaultValue != null) {
                        evalExpr(prop.defaultValue, env, thisArg)
                    } else {
                        raw
                    }
                    bindPattern(prop.pattern, resolved, kind, env, thisArg)
                }
                pattern.rest?.let { restName ->
                    val restObj = EjsValue.Obj()
                    for ((k, v) in obj.snapshotProperties()) {
                        if (k !in usedKeys) restObj.setProp(k, v)
                    }
                    bindPattern(EjsPattern.Ident(restName), restObj, kind, env, thisArg)
                }
            }
        }
    }

    private fun assignPattern(
        pattern: EjsPattern,
        value: EjsValue,
        env: EjsEnvironment,
        thisArg: EjsValue,
    ) {
        when (pattern) {
            is EjsPattern.Ident -> env.set(pattern.name, value)
            is EjsPattern.ArrayPat -> {
                val items = EjsStdLib.iterableToList(value)
                for (i in pattern.elements.indices) {
                    val el = pattern.elements[i] ?: continue
                    val raw = items.getOrElse(i) { EjsValue.Undefined }
                    val resolved = if (raw === EjsValue.Undefined && el.defaultValue != null) {
                        evalExpr(el.defaultValue, env, thisArg)
                    } else {
                        raw
                    }
                    assignPattern(el.pattern, resolved, env, thisArg)
                }
                pattern.rest?.let { restPat ->
                    val tail = if (pattern.elements.size < items.size) {
                        items.subList(pattern.elements.size, items.size).toMutableList()
                    } else {
                        mutableListOf()
                    }
                    assignPattern(restPat, EjsValue.Arr(tail), env, thisArg)
                }
            }
            is EjsPattern.ObjectPat -> {
                val obj = value as? EjsValue.Obj
                    ?: throw EjsRuntimeException("Cannot destructure non-object value")
                val usedKeys = HashSet<String>()
                for (prop in pattern.properties) {
                    usedKeys += prop.key
                    val raw = obj.getProp(prop.key)
                    val resolved = if (raw === EjsValue.Undefined && prop.defaultValue != null) {
                        evalExpr(prop.defaultValue, env, thisArg)
                    } else {
                        raw
                    }
                    assignPattern(prop.pattern, resolved, env, thisArg)
                }
                pattern.rest?.let { restName ->
                    val restObj = EjsValue.Obj()
                    for ((k, v) in obj.snapshotProperties()) {
                        if (k !in usedKeys) restObj.setProp(k, v)
                    }
                    env.set(restName, restObj)
                }
            }
        }
    }

    private fun tick(line: Int) {
        stepsExecuted++
        if (stepsExecuted > options.maxSteps) {
            throw wrapError(
                EjsLimitExceededException("EJS script exceeded maximum execution steps (${options.maxSteps})"),
                line,
            )
        }
    }

    private fun wrapError(error: EjsException, jsLine: Int?): EjsException {
        if (error.snippet != null) return error
        val tpl = compiledTemplate ?: return error
        val tplLine = tpl.mapTemplateLine(jsLine ?: error.line)
        val snippet = tplLine?.let { EjsValues.formatSnippet(tpl.template, it, error.column ?: 1) }
        return when (error) {
            is EjsLimitExceededException -> EjsLimitExceededException(error.rawMessage, tplLine, error.column)
            is EjsSyntaxException -> EjsSyntaxException(error.rawMessage, tplLine, error.column, snippet, error)
            else -> EjsRuntimeException(error.rawMessage, tplLine, error.column, snippet, error)
        }
    }
}
