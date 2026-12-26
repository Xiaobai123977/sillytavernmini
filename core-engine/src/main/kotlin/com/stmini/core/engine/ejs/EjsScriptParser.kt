package com.stmini.core.engine.ejs

/**
 * AST definitions for the JavaScript subset evaluated inside EJS templates.
 */
data class EjsProgram(val statements: List<EjsStmt>)

enum class EjsVarKind { VAR, LET, CONST }

sealed class EjsPattern {
    data class Ident(val name: String) : EjsPattern()
    data class ArrayPat(val elements: List<ArrayElement?>, val rest: EjsPattern? = null) : EjsPattern() {
        data class ArrayElement(val pattern: EjsPattern, val defaultValue: EjsExpr? = null)
    }
    data class ObjectPat(val properties: List<ObjectProp>, val rest: String? = null) : EjsPattern() {
        data class ObjectProp(val key: String, val pattern: EjsPattern, val defaultValue: EjsExpr? = null)
    }
}

data class EjsParam(
    val pattern: EjsPattern,
    val defaultValue: EjsExpr? = null,
    val isRest: Boolean = false,
)

sealed class EjsFuncBody {
    data class Block(val statements: List<EjsStmt>) : EjsFuncBody()
    data class Expr(val expression: EjsExpr) : EjsFuncBody()
}

data class EjsVarDeclarator(
    val pattern: EjsPattern,
    val initializer: EjsExpr?,
)

sealed class EjsStmt {
    abstract val line: Int

    data class Empty(override val line: Int) : EjsStmt()
    data class Block(val statements: List<EjsStmt>, override val line: Int) : EjsStmt()
    data class ExprStmt(val expr: EjsExpr, override val line: Int) : EjsStmt()
    data class VarDecl(val kind: EjsVarKind, val declarators: List<EjsVarDeclarator>, override val line: Int) : EjsStmt()
    data class If(val condition: EjsExpr, val thenBranch: EjsStmt, val elseBranch: EjsStmt?, override val line: Int) : EjsStmt()
    data class While(val condition: EjsExpr, val body: EjsStmt, override val line: Int) : EjsStmt()
    data class DoWhile(val body: EjsStmt, val condition: EjsExpr, override val line: Int) : EjsStmt()
    data class For(
        val init: EjsStmt?,
        val condition: EjsExpr?,
        val update: EjsExpr?,
        val body: EjsStmt,
        override val line: Int,
    ) : EjsStmt()
    data class ForOf(
        val varKind: EjsVarKind?,
        val target: EjsPattern,
        val iterable: EjsExpr,
        val body: EjsStmt,
        override val line: Int,
    ) : EjsStmt()
    data class ForIn(
        val varKind: EjsVarKind?,
        val target: EjsPattern,
        val obj: EjsExpr,
        val body: EjsStmt,
        override val line: Int,
    ) : EjsStmt()
    data class Switch(val discriminant: EjsExpr, val cases: List<SwitchCase>, override val line: Int) : EjsStmt() {
        data class SwitchCase(val test: EjsExpr?, val consequent: List<EjsStmt>)
    }
    data class Break(override val line: Int) : EjsStmt()
    data class Continue(override val line: Int) : EjsStmt()
    data class Return(val value: EjsExpr?, override val line: Int) : EjsStmt()
    data class Throw(val value: EjsExpr, override val line: Int) : EjsStmt()
    data class Try(
        val tryBlock: Block,
        val catchParam: EjsPattern?,
        val catchBlock: Block?,
        val finallyBlock: Block?,
        override val line: Int,
    ) : EjsStmt()
    data class FuncDecl(
        val name: String,
        val params: List<EjsParam>,
        val body: List<EjsStmt>,
        override val line: Int,
    ) : EjsStmt()
}

sealed class EjsExpr {
    abstract val line: Int

    data class Literal(val value: EjsValue, override val line: Int) : EjsExpr()
    data class Ident(val name: String, override val line: Int) : EjsExpr()
    data class This(override val line: Int) : EjsExpr()
    data class RegexLit(val pattern: String, val flags: String, override val line: Int) : EjsExpr()
    data class TemplateLit(val quasis: List<String>, val expressions: List<EjsExpr>, override val line: Int) : EjsExpr()
    data class ArrayLit(val elements: List<ArrayItem>, override val line: Int) : EjsExpr() {
        data class ArrayItem(val expr: EjsExpr, val isSpread: Boolean = false)
    }
    data class ObjectLit(val entries: List<ObjectEntry>, override val line: Int) : EjsExpr() {
        sealed class ObjectEntry {
            data class Prop(val keyExpr: EjsExpr?, val staticKey: String?, val value: EjsExpr) : ObjectEntry()
            data class Spread(val expr: EjsExpr) : ObjectEntry()
        }
    }
    data class Unary(val op: String, val operand: EjsExpr, override val line: Int) : EjsExpr()
    data class Update(val op: String, val target: EjsExpr, val prefix: Boolean, override val line: Int) : EjsExpr()
    data class Binary(val op: String, val left: EjsExpr, val right: EjsExpr, override val line: Int) : EjsExpr()
    data class Logical(val op: String, val left: EjsExpr, val right: EjsExpr, override val line: Int) : EjsExpr()
    data class Conditional(val test: EjsExpr, val consequent: EjsExpr, val alternate: EjsExpr, override val line: Int) : EjsExpr()
    data class Assign(val op: String, val target: EjsExpr, val value: EjsExpr, override val line: Int) : EjsExpr()
    data class DestructureAssign(val pattern: EjsPattern, val value: EjsExpr, override val line: Int) : EjsExpr()
    data class Member(
        val obj: EjsExpr,
        val property: String?,
        val computedExpr: EjsExpr?,
        val optional: Boolean,
        override val line: Int,
    ) : EjsExpr()
    data class Call(
        val callee: EjsExpr,
        val args: List<CallArg>,
        val optional: Boolean,
        override val line: Int,
    ) : EjsExpr() {
        data class CallArg(val expr: EjsExpr, val isSpread: Boolean = false)
    }
    data class New(val callee: EjsExpr, val args: List<Call.CallArg>, override val line: Int) : EjsExpr()
    data class FuncExpr(
        val name: String?,
        val params: List<EjsParam>,
        val body: EjsFuncBody,
        val isArrow: Boolean,
        override val line: Int,
    ) : EjsExpr()
    data class Sequence(val expressions: List<EjsExpr>, override val line: Int) : EjsExpr()
}

/**
 * Recursive-descent parser for the EJS JavaScript subset.
 */
internal class EjsScriptParser(private val tokens: List<EjsToken>) {
    private var idx = 0

    fun parseProgram(): EjsProgram {
        val statements = mutableListOf<EjsStmt>()
        while (!check(EjsTokenType.EOF)) {
            statements += parseStatement()
        }
        return EjsProgram(statements)
    }

    private fun parseStatement(): EjsStmt {
        val tok = peek()
        return when (tok.type) {
            EjsTokenType.SEMICOLON -> {
                advance()
                EjsStmt.Empty(tok.line)
            }
            EjsTokenType.LBRACE -> parseBlock()
            EjsTokenType.VAR, EjsTokenType.LET, EjsTokenType.CONST -> parseVarDecl(consumeSemi = true)
            EjsTokenType.IF -> parseIf()
            EjsTokenType.WHILE -> parseWhile()
            EjsTokenType.DO -> parseDoWhile()
            EjsTokenType.FOR -> parseFor()
            EjsTokenType.SWITCH -> parseSwitch()
            EjsTokenType.BREAK -> {
                advance()
                consumeOptionalSemi()
                EjsStmt.Break(tok.line)
            }
            EjsTokenType.CONTINUE -> {
                advance()
                consumeOptionalSemi()
                EjsStmt.Continue(tok.line)
            }
            EjsTokenType.RETURN -> parseReturn()
            EjsTokenType.THROW -> {
                advance()
                val value = parseExpression()
                consumeOptionalSemi()
                EjsStmt.Throw(value, tok.line)
            }
            EjsTokenType.TRY -> parseTry()
            EjsTokenType.FUNCTION -> parseFuncDecl()
            EjsTokenType.ASYNC -> {
                if (peekAt(1).type == EjsTokenType.FUNCTION) {
                    advance() // consume async
                    parseFuncDecl()
                } else {
                    val expr = parseExpression()
                    consumeOptionalSemi()
                    EjsStmt.ExprStmt(expr, tok.line)
                }
            }
            else -> {
                val expr = parseExpression()
                consumeOptionalSemi()
                EjsStmt.ExprStmt(expr, tok.line)
            }
        }
    }

    private fun parseBlock(): EjsStmt.Block {
        val start = expect(EjsTokenType.LBRACE, "Expected '{'")
        val stmts = mutableListOf<EjsStmt>()
        while (!check(EjsTokenType.RBRACE) && !check(EjsTokenType.EOF)) {
            stmts += parseStatement()
        }
        expect(EjsTokenType.RBRACE, "Expected '}'")
        return EjsStmt.Block(stmts, start.line)
    }

    private fun parseVarDecl(consumeSemi: Boolean): EjsStmt.VarDecl {
        val kw = advance()
        val kind = when (kw.type) {
            EjsTokenType.VAR -> EjsVarKind.VAR
            EjsTokenType.LET -> EjsVarKind.LET
            EjsTokenType.CONST -> EjsVarKind.CONST
            else -> error("Unexpected var keyword ${kw.lexeme}")
        }
        val declarators = mutableListOf<EjsVarDeclarator>()
        do {
            val pattern = parsePattern()
            val init = if (match(EjsTokenType.ASSIGN)) parseAssignment() else null
            declarators += EjsVarDeclarator(pattern, init)
        } while (match(EjsTokenType.COMMA))
        if (consumeSemi) consumeOptionalSemi()
        return EjsStmt.VarDecl(kind, declarators, kw.line)
    }

    private fun parsePattern(): EjsPattern {
        val tok = peek()
        return when (tok.type) {
            EjsTokenType.IDENT, EjsTokenType.ASYNC, EjsTokenType.OF -> {
                advance()
                EjsPattern.Ident(tok.lexeme)
            }
            EjsTokenType.LBRACKET -> {
                advance()
                val elements = mutableListOf<EjsPattern.ArrayPat.ArrayElement?>()
                var rest: EjsPattern? = null
                while (!check(EjsTokenType.RBRACKET) && !check(EjsTokenType.EOF)) {
                    if (match(EjsTokenType.COMMA)) {
                        elements += null
                        continue
                    }
                    if (match(EjsTokenType.SPREAD)) {
                        rest = parsePattern()
                        match(EjsTokenType.COMMA)
                        break
                    }
                    val pat = parsePattern()
                    val def = if (match(EjsTokenType.ASSIGN)) parseAssignment() else null
                    elements += EjsPattern.ArrayPat.ArrayElement(pat, def)
                    if (!match(EjsTokenType.COMMA)) break
                }
                expect(EjsTokenType.RBRACKET, "Expected ']' in array destructuring pattern")
                EjsPattern.ArrayPat(elements, rest)
            }
            EjsTokenType.LBRACE -> {
                advance()
                val props = mutableListOf<EjsPattern.ObjectPat.ObjectProp>()
                var rest: String? = null
                while (!check(EjsTokenType.RBRACE) && !check(EjsTokenType.EOF)) {
                    if (match(EjsTokenType.SPREAD)) {
                        rest = expectIdentifierName("Expected rest identifier in object pattern")
                        match(EjsTokenType.COMMA)
                        break
                    }
                    val key = parsePropertyKeyName()
                    val pat = if (match(EjsTokenType.COLON)) parsePattern() else EjsPattern.Ident(key)
                    val def = if (match(EjsTokenType.ASSIGN)) parseAssignment() else null
                    props += EjsPattern.ObjectPat.ObjectProp(key, pat, def)
                    if (!match(EjsTokenType.COMMA)) break
                }
                expect(EjsTokenType.RBRACE, "Expected '}' in object destructuring pattern")
                EjsPattern.ObjectPat(props, rest)
            }
            else -> throw syntaxError("Expected binding identifier or destructuring pattern", tok)
        }
    }

    private fun parseIf(): EjsStmt.If {
        val kw = advance()
        expect(EjsTokenType.LPAREN, "Expected '(' after 'if'")
        val cond = parseExpression()
        expect(EjsTokenType.RPAREN, "Expected ')' after if condition")
        val thenBranch = parseStatement()
        val elseBranch = if (match(EjsTokenType.ELSE)) parseStatement() else null
        return EjsStmt.If(cond, thenBranch, elseBranch, kw.line)
    }

    private fun parseWhile(): EjsStmt.While {
        val kw = advance()
        expect(EjsTokenType.LPAREN, "Expected '(' after 'while'")
        val cond = parseExpression()
        expect(EjsTokenType.RPAREN, "Expected ')' after while condition")
        val body = parseStatement()
        return EjsStmt.While(cond, body, kw.line)
    }

    private fun parseDoWhile(): EjsStmt.DoWhile {
        val kw = advance()
        val body = parseStatement()
        expect(EjsTokenType.WHILE, "Expected 'while' after do body")
        expect(EjsTokenType.LPAREN, "Expected '(' after 'while'")
        val cond = parseExpression()
        expect(EjsTokenType.RPAREN, "Expected ')' after do-while condition")
        consumeOptionalSemi()
        return EjsStmt.DoWhile(body, cond, kw.line)
    }

    private fun parseFor(): EjsStmt {
        val kw = advance()
        expect(EjsTokenType.LPAREN, "Expected '(' after 'for'")

        if (check(EjsTokenType.VAR) || check(EjsTokenType.LET) || check(EjsTokenType.CONST)) {
            val savedIdx = idx
            val varTok = advance()
            val varKind = when (varTok.type) {
                EjsTokenType.VAR -> EjsVarKind.VAR
                EjsTokenType.LET -> EjsVarKind.LET
                else -> EjsVarKind.CONST
            }
            val pattern = parsePattern()
            if (match(EjsTokenType.OF)) {
                val iterable = parseExpression()
                expect(EjsTokenType.RPAREN, "Expected ')' after for-of header")
                return EjsStmt.ForOf(varKind, pattern, iterable, parseStatement(), kw.line)
            }
            if (match(EjsTokenType.IN)) {
                val obj = parseExpression()
                expect(EjsTokenType.RPAREN, "Expected ')' after for-in header")
                return EjsStmt.ForIn(varKind, pattern, obj, parseStatement(), kw.line)
            }
            // Backtrack for standard C-style for(let i = 0; ...)
            idx = savedIdx
            val init = parseVarDecl(consumeSemi = false)
            expect(EjsTokenType.SEMICOLON, "Expected ';' after for initializer")
            val cond = if (!check(EjsTokenType.SEMICOLON)) parseExpression() else null
            expect(EjsTokenType.SEMICOLON, "Expected ';' after for condition")
            val update = if (!check(EjsTokenType.RPAREN)) parseExpression() else null
            expect(EjsTokenType.RPAREN, "Expected ')' after for clauses")
            return EjsStmt.For(init, cond, update, parseStatement(), kw.line)
        }

        if (match(EjsTokenType.SEMICOLON)) {
            val cond = if (!check(EjsTokenType.SEMICOLON)) parseExpression() else null
            expect(EjsTokenType.SEMICOLON, "Expected ';' after for condition")
            val update = if (!check(EjsTokenType.RPAREN)) parseExpression() else null
            expect(EjsTokenType.RPAREN, "Expected ')' after for clauses")
            return EjsStmt.For(null, cond, update, parseStatement(), kw.line)
        }

        // Check `for (x of ...)` or `for (x in ...)` without declaration keyword
        val savedIdx = idx
        if (check(EjsTokenType.IDENT) && (peekAt(1).type == EjsTokenType.OF || peekAt(1).type == EjsTokenType.IN)) {
            val name = advance().lexeme
            val isOf = match(EjsTokenType.OF)
            if (!isOf) expect(EjsTokenType.IN, "Expected 'in' or 'of'")
            val rhs = parseExpression()
            expect(EjsTokenType.RPAREN, "Expected ')' after for header")
            val body = parseStatement()
            return if (isOf) {
                EjsStmt.ForOf(null, EjsPattern.Ident(name), rhs, body, kw.line)
            } else {
                EjsStmt.ForIn(null, EjsPattern.Ident(name), rhs, body, kw.line)
            }
        }
        idx = savedIdx

        val initExpr = parseExpression()
        expect(EjsTokenType.SEMICOLON, "Expected ';' after for initializer")
        val cond = if (!check(EjsTokenType.SEMICOLON)) parseExpression() else null
        expect(EjsTokenType.SEMICOLON, "Expected ';' after for condition")
        val update = if (!check(EjsTokenType.RPAREN)) parseExpression() else null
        expect(EjsTokenType.RPAREN, "Expected ')' after for clauses")
        return EjsStmt.For(EjsStmt.ExprStmt(initExpr, initExpr.line), cond, update, parseStatement(), kw.line)
    }

    private fun parseSwitch(): EjsStmt.Switch {
        val kw = advance()
        expect(EjsTokenType.LPAREN, "Expected '(' after 'switch'")
        val discriminant = parseExpression()
        expect(EjsTokenType.RPAREN, "Expected ')' after switch expression")
        expect(EjsTokenType.LBRACE, "Expected '{' before switch body")
        val cases = mutableListOf<EjsStmt.Switch.SwitchCase>()
        while (!check(EjsTokenType.RBRACE) && !check(EjsTokenType.EOF)) {
            val test = when {
                match(EjsTokenType.CASE) -> {
                    val expr = parseExpression()
                    expect(EjsTokenType.COLON, "Expected ':' after case expression")
                    expr
                }
                match(EjsTokenType.DEFAULT) -> {
                    expect(EjsTokenType.COLON, "Expected ':' after default")
                    null
                }
                else -> throw syntaxError("Expected 'case' or 'default' inside switch", peek())
            }
            val consequent = mutableListOf<EjsStmt>()
            while (!check(EjsTokenType.CASE) && !check(EjsTokenType.DEFAULT) &&
                !check(EjsTokenType.RBRACE) && !check(EjsTokenType.EOF)
            ) {
                consequent += parseStatement()
            }
            cases += EjsStmt.Switch.SwitchCase(test, consequent)
        }
        expect(EjsTokenType.RBRACE, "Expected '}' after switch body")
        return EjsStmt.Switch(discriminant, cases, kw.line)
    }

    private fun parseReturn(): EjsStmt.Return {
        val kw = advance()
        val value = if (check(EjsTokenType.SEMICOLON) || check(EjsTokenType.RBRACE) ||
            check(EjsTokenType.EOF) || peek().hadNewlineBefore
        ) {
            null
        } else {
            parseExpression()
        }
        consumeOptionalSemi()
        return EjsStmt.Return(value, kw.line)
    }

    private fun parseTry(): EjsStmt.Try {
        val kw = advance()
        val tryBlock = parseBlock()
        var catchParam: EjsPattern? = null
        var catchBlock: EjsStmt.Block? = null
        var finallyBlock: EjsStmt.Block? = null
        if (match(EjsTokenType.CATCH)) {
            if (match(EjsTokenType.LPAREN)) {
                catchParam = parsePattern()
                expect(EjsTokenType.RPAREN, "Expected ')' after catch parameter")
            }
            catchBlock = parseBlock()
        }
        if (match(EjsTokenType.FINALLY)) {
            finallyBlock = parseBlock()
        }
        if (catchBlock == null && finallyBlock == null) {
            throw syntaxError("Missing catch or finally after try", kw)
        }
        return EjsStmt.Try(tryBlock, catchParam, catchBlock, finallyBlock, kw.line)
    }

    private fun parseFuncDecl(): EjsStmt.FuncDecl {
        val kw = expect(EjsTokenType.FUNCTION, "Expected 'function'")
        val name = expectIdentifierName("Expected function name")
        val params = parseParamList()
        val body = parseBlock().statements
        return EjsStmt.FuncDecl(name, params, body, kw.line)
    }

    private fun parseParamList(): List<EjsParam> {
        expect(EjsTokenType.LPAREN, "Expected '(' before parameter list")
        val params = mutableListOf<EjsParam>()
        while (!check(EjsTokenType.RPAREN) && !check(EjsTokenType.EOF)) {
            if (match(EjsTokenType.SPREAD)) {
                params += EjsParam(parsePattern(), null, isRest = true)
                match(EjsTokenType.COMMA)
                break
            }
            val pat = parsePattern()
            val def = if (match(EjsTokenType.ASSIGN)) parseAssignment() else null
            params += EjsParam(pat, def, isRest = false)
            if (!match(EjsTokenType.COMMA)) break
        }
        expect(EjsTokenType.RPAREN, "Expected ')' after parameter list")
        return params
    }

    private fun parseExpression(): EjsExpr {
        val first = parseAssignment()
        if (!check(EjsTokenType.COMMA)) return first
        val list = mutableListOf(first)
        while (match(EjsTokenType.COMMA)) {
            list += parseAssignment()
        }
        return EjsExpr.Sequence(list, first.line)
    }

    private fun parseAssignment(): EjsExpr {
        // Check arrow function forms first:
        // 1) `async? ident => ...`
        // 2) `async? (params) => ...`
        if (isArrowFunctionStart()) {
            return parseArrowFunction()
        }

        val left = parseConditional()
        val tok = peek()
        val op = when (tok.type) {
            EjsTokenType.ASSIGN -> "="
            EjsTokenType.PLUS_ASSIGN -> "+="
            EjsTokenType.MINUS_ASSIGN -> "-="
            EjsTokenType.STAR_ASSIGN -> "*="
            EjsTokenType.SLASH_ASSIGN -> "/="
            EjsTokenType.PERCENT_ASSIGN -> "%="
            EjsTokenType.POWER_ASSIGN -> "**="
            EjsTokenType.AND_ASSIGN -> "&&="
            EjsTokenType.OR_ASSIGN -> "||="
            EjsTokenType.NULLISH_ASSIGN -> "??="
            else -> return left
        }
        advance()
        val right = parseAssignment()
        if (op == "=" && (left is EjsExpr.ArrayLit || left is EjsExpr.ObjectLit)) {
            val pattern = exprToPattern(left)
            return EjsExpr.DestructureAssign(pattern, right, tok.line)
        }
        return EjsExpr.Assign(op, left, right, tok.line)
    }

    private fun exprToPattern(expr: EjsExpr): EjsPattern = when (expr) {
        is EjsExpr.Ident -> EjsPattern.Ident(expr.name)
        is EjsExpr.ArrayLit -> {
            val elems = mutableListOf<EjsPattern.ArrayPat.ArrayElement?>()
            var rest: EjsPattern? = null
            for (item in expr.elements) {
                if (item.isSpread) {
                    rest = exprToPattern(item.expr)
                    break
                }
                if (item.expr is EjsExpr.Assign && item.expr.op == "=") {
                    elems += EjsPattern.ArrayPat.ArrayElement(exprToPattern(item.expr.target), item.expr.value)
                } else {
                    elems += EjsPattern.ArrayPat.ArrayElement(exprToPattern(item.expr), null)
                }
            }
            EjsPattern.ArrayPat(elems, rest)
        }
        is EjsExpr.ObjectLit -> {
            val props = mutableListOf<EjsPattern.ObjectPat.ObjectProp>()
            var rest: String? = null
            for (entry in expr.entries) {
                when (entry) {
                    is EjsExpr.ObjectLit.ObjectEntry.Spread -> {
                        val ident = entry.expr as? EjsExpr.Ident
                            ?: throw EjsSyntaxException("Invalid rest target in object destructuring", expr.line)
                        rest = ident.name
                    }
                    is EjsExpr.ObjectLit.ObjectEntry.Prop -> {
                        val key = entry.staticKey
                            ?: throw EjsSyntaxException("Computed keys not supported in destructuring assignment", expr.line)
                        if (entry.value is EjsExpr.Assign && entry.value.op == "=") {
                            props += EjsPattern.ObjectPat.ObjectProp(key, exprToPattern(entry.value.target), entry.value.value)
                        } else {
                            props += EjsPattern.ObjectPat.ObjectProp(key, exprToPattern(entry.value), null)
                        }
                    }
                }
            }
            EjsPattern.ObjectPat(props, rest)
        }
        else -> throw EjsSyntaxException("Invalid destructuring assignment target", expr.line)
    }

    private fun isArrowFunctionStart(): Boolean {
        var cursor = idx
        if (tokens.getOrNull(cursor)?.type == EjsTokenType.ASYNC) {
            cursor++
        }
        val cur = tokens.getOrNull(cursor) ?: return false
        if ((cur.type == EjsTokenType.IDENT || cur.type == EjsTokenType.OF) &&
            tokens.getOrNull(cursor + 1)?.type == EjsTokenType.ARROW &&
            !tokens[cursor + 1].hadNewlineBefore
        ) {
            return true
        }
        if (cur.type == EjsTokenType.LPAREN) {
            var depth = 0
            while (cursor < tokens.size) {
                when (tokens[cursor].type) {
                    EjsTokenType.LPAREN -> depth++
                    EjsTokenType.RPAREN -> {
                        depth--
                        if (depth == 0) {
                            val next = tokens.getOrNull(cursor + 1)
                            return next?.type == EjsTokenType.ARROW && !next.hadNewlineBefore
                        }
                    }
                    EjsTokenType.EOF -> return false
                    else -> {}
                }
                cursor++
            }
        }
        return false
    }

    private fun parseArrowFunction(): EjsExpr.FuncExpr {
        val startLine = peek().line
        match(EjsTokenType.ASYNC)
        val params = if (check(EjsTokenType.LPAREN)) {
            parseParamList()
        } else {
            val name = expectIdentifierName("Expected arrow parameter")
            listOf(EjsParam(EjsPattern.Ident(name)))
        }
        expect(EjsTokenType.ARROW, "Expected '=>'")
        val body = if (check(EjsTokenType.LBRACE)) {
            EjsFuncBody.Block(parseBlock().statements)
        } else {
            EjsFuncBody.Expr(parseAssignment())
        }
        return EjsExpr.FuncExpr(null, params, body, isArrow = true, line = startLine)
    }

    private fun parseConditional(): EjsExpr {
        val expr = parseNullishOrLogical()
        if (!match(EjsTokenType.QUESTION)) return expr
        val consequent = parseAssignment()
        expect(EjsTokenType.COLON, "Expected ':' in conditional expression")
        val alternate = parseAssignment()
        return EjsExpr.Conditional(expr, consequent, alternate, expr.line)
    }

    private fun parseNullishOrLogical(): EjsExpr {
        var left = parseLogicalOr()
        while (match(EjsTokenType.NULLISH)) {
            val right = parseLogicalOr()
            left = EjsExpr.Logical("??", left, right, left.line)
        }
        return left
    }

    private fun parseLogicalOr(): EjsExpr {
        var left = parseLogicalAnd()
        while (match(EjsTokenType.OR)) {
            val right = parseLogicalAnd()
            left = EjsExpr.Logical("||", left, right, left.line)
        }
        return left
    }

    private fun parseLogicalAnd(): EjsExpr {
        var left = parseBitwiseOr()
        while (match(EjsTokenType.AND)) {
            val right = parseBitwiseOr()
            left = EjsExpr.Logical("&&", left, right, left.line)
        }
        return left
    }

    private fun parseBitwiseOr(): EjsExpr {
        var left = parseBitwiseXor()
        while (match(EjsTokenType.BIT_OR)) {
            left = EjsExpr.Binary("|", left, parseBitwiseXor(), left.line)
        }
        return left
    }

    private fun parseBitwiseXor(): EjsExpr {
        var left = parseBitwiseAnd()
        while (match(EjsTokenType.BIT_XOR)) {
            left = EjsExpr.Binary("^", left, parseBitwiseAnd(), left.line)
        }
        return left
    }

    private fun parseBitwiseAnd(): EjsExpr {
        var left = parseEquality()
        while (match(EjsTokenType.BIT_AND)) {
            left = EjsExpr.Binary("&", left, parseEquality(), left.line)
        }
        return left
    }

    private fun parseEquality(): EjsExpr {
        var left = parseRelational()
        while (true) {
            val op = when (peek().type) {
                EjsTokenType.STRICT_EQ -> "==="
                EjsTokenType.STRICT_NEQ -> "!=="
                EjsTokenType.EQ -> "=="
                EjsTokenType.NEQ -> "!="
                else -> break
            }
            advance()
            left = EjsExpr.Binary(op, left, parseRelational(), left.line)
        }
        return left
    }

    private fun parseRelational(): EjsExpr {
        var left = parseShift()
        while (true) {
            val op = when (peek().type) {
                EjsTokenType.LT -> "<"
                EjsTokenType.LTE -> "<="
                EjsTokenType.GT -> ">"
                EjsTokenType.GTE -> ">="
                EjsTokenType.IN -> "in"
                EjsTokenType.INSTANCEOF -> "instanceof"
                else -> break
            }
            advance()
            left = EjsExpr.Binary(op, left, parseShift(), left.line)
        }
        return left
    }

    private fun parseShift(): EjsExpr {
        var left = parseAdditive()
        while (true) {
            val op = when (peek().type) {
                EjsTokenType.SHL -> "<<"
                EjsTokenType.SHR -> ">>"
                EjsTokenType.USHR -> ">>>"
                else -> break
            }
            advance()
            left = EjsExpr.Binary(op, left, parseAdditive(), left.line)
        }
        return left
    }

    private fun parseAdditive(): EjsExpr {
        var left = parseMultiplicative()
        while (true) {
            val op = when (peek().type) {
                EjsTokenType.PLUS -> "+"
                EjsTokenType.MINUS -> "-"
                else -> break
            }
            advance()
            left = EjsExpr.Binary(op, left, parseMultiplicative(), left.line)
        }
        return left
    }

    private fun parseMultiplicative(): EjsExpr {
        var left = parseExponentiation()
        while (true) {
            val op = when (peek().type) {
                EjsTokenType.STAR -> "*"
                EjsTokenType.SLASH -> "/"
                EjsTokenType.PERCENT -> "%"
                else -> break
            }
            advance()
            left = EjsExpr.Binary(op, left, parseExponentiation(), left.line)
        }
        return left
    }

    private fun parseExponentiation(): EjsExpr {
        val left = parseUnary()
        if (match(EjsTokenType.POWER)) {
            val right = parseExponentiation()
            return EjsExpr.Binary("**", left, right, left.line)
        }
        return left
    }

    private fun parseUnary(): EjsExpr {
        val tok = peek()
        return when (tok.type) {
            EjsTokenType.NOT,
            EjsTokenType.MINUS,
            EjsTokenType.PLUS,
            EjsTokenType.BIT_NOT,
            EjsTokenType.TYPEOF,
            EjsTokenType.VOID,
            EjsTokenType.DELETE,
            EjsTokenType.AWAIT,
            -> {
                advance()
                EjsExpr.Unary(tok.lexeme, parseUnary(), tok.line)
            }
            EjsTokenType.PLUS_PLUS, EjsTokenType.MINUS_MINUS -> {
                advance()
                EjsExpr.Update(tok.lexeme, parseUnary(), prefix = true, line = tok.line)
            }
            else -> parsePostfix()
        }
    }

    private fun parsePostfix(): EjsExpr {
        val expr = parseCallAndMember()
        val next = peek()
        if (!next.hadNewlineBefore && (next.type == EjsTokenType.PLUS_PLUS || next.type == EjsTokenType.MINUS_MINUS)) {
            advance()
            return EjsExpr.Update(next.lexeme, expr, prefix = false, line = next.line)
        }
        return expr
    }

    private fun parseCallAndMember(): EjsExpr {
        var expr = if (match(EjsTokenType.NEW)) {
            parseNewExpr(tokens[idx - 1].line)
        } else {
            parsePrimary()
        }

        while (true) {
            expr = when (peek().type) {
                EjsTokenType.DOT -> {
                    val dot = advance()
                    val prop = expectPropertyName()
                    EjsExpr.Member(expr, prop, null, optional = false, line = dot.line)
                }
                EjsTokenType.OPTIONAL_CHAIN -> {
                    val opt = advance()
                    when {
                        match(EjsTokenType.LBRACKET) -> {
                            val propExpr = parseExpression()
                            expect(EjsTokenType.RBRACKET, "Expected ']'")
                            EjsExpr.Member(expr, null, propExpr, optional = true, line = opt.line)
                        }
                        check(EjsTokenType.LPAREN) -> {
                            val args = parseCallArgs()
                            EjsExpr.Call(expr, args, optional = true, line = opt.line)
                        }
                        else -> {
                            val prop = expectPropertyName()
                            EjsExpr.Member(expr, prop, null, optional = true, line = opt.line)
                        }
                    }
                }
                EjsTokenType.LBRACKET -> {
                    val lbr = advance()
                    val propExpr = parseExpression()
                    expect(EjsTokenType.RBRACKET, "Expected ']'")
                    EjsExpr.Member(expr, null, propExpr, optional = false, line = lbr.line)
                }
                EjsTokenType.LPAREN -> {
                    val lpar = peek()
                    val args = parseCallArgs()
                    EjsExpr.Call(expr, args, optional = false, line = lpar.line)
                }
                else -> return expr
            }
        }
    }

    private fun parseNewExpr(startLine: Int): EjsExpr {
        var callee = parsePrimary()
        while (true) {
            callee = when (peek().type) {
                EjsTokenType.DOT -> {
                    val dot = advance()
                    EjsExpr.Member(callee, expectPropertyName(), null, optional = false, line = dot.line)
                }
                EjsTokenType.LBRACKET -> {
                    val lbr = advance()
                    val propExpr = parseExpression()
                    expect(EjsTokenType.RBRACKET, "Expected ']'")
                    EjsExpr.Member(callee, null, propExpr, optional = false, line = lbr.line)
                }
                else -> break
            }
        }
        val args = if (check(EjsTokenType.LPAREN)) parseCallArgs() else emptyList()
        return EjsExpr.New(callee, args, startLine)
    }

    private fun parseCallArgs(): List<EjsExpr.Call.CallArg> {
        expect(EjsTokenType.LPAREN, "Expected '('")
        val args = mutableListOf<EjsExpr.Call.CallArg>()
        while (!check(EjsTokenType.RPAREN) && !check(EjsTokenType.EOF)) {
            val isSpread = match(EjsTokenType.SPREAD)
            args += EjsExpr.Call.CallArg(parseAssignment(), isSpread)
            if (!match(EjsTokenType.COMMA)) break
        }
        expect(EjsTokenType.RPAREN, "Expected ')'")
        return args
    }

    private fun parsePrimary(): EjsExpr {
        val tok = peek()
        return when (tok.type) {
            EjsTokenType.NUMBER -> {
                advance()
                EjsExpr.Literal(EjsValue.Num(EjsValues.parseJsNumberString(tok.lexeme)), tok.line)
            }
            EjsTokenType.STRING -> {
                advance()
                EjsExpr.Literal(EjsValue.Str(tok.lexeme), tok.line)
            }
            EjsTokenType.TRUE -> {
                advance()
                EjsExpr.Literal(EjsValue.Bool(true), tok.line)
            }
            EjsTokenType.FALSE -> {
                advance()
                EjsExpr.Literal(EjsValue.Bool(false), tok.line)
            }
            EjsTokenType.NULL -> {
                advance()
                EjsExpr.Literal(EjsValue.Null, tok.line)
            }
            EjsTokenType.UNDEFINED -> {
                advance()
                EjsExpr.Literal(EjsValue.Undefined, tok.line)
            }
            EjsTokenType.THIS -> {
                advance()
                EjsExpr.This(tok.line)
            }
            EjsTokenType.REGEX -> {
                advance()
                EjsExpr.RegexLit(tok.lexeme, tok.regexFlags, tok.line)
            }
            EjsTokenType.NO_SUB_TEMPLATE -> {
                advance()
                EjsExpr.TemplateLit(listOf(tok.lexeme), emptyList(), tok.line)
            }
            EjsTokenType.TEMPLATE_HEAD -> parseTemplateLiteral()
            EjsTokenType.IDENT, EjsTokenType.OF, EjsTokenType.ASYNC -> {
                if (tok.type == EjsTokenType.ASYNC && peekAt(1).type == EjsTokenType.FUNCTION) {
                    advance()
                    parseFuncExpr()
                } else {
                    advance()
                    EjsExpr.Ident(tok.lexeme, tok.line)
                }
            }
            EjsTokenType.LPAREN -> {
                advance()
                val expr = parseExpression()
                expect(EjsTokenType.RPAREN, "Expected ')'")
                expr
            }
            EjsTokenType.LBRACKET -> parseArrayLiteral()
            EjsTokenType.LBRACE -> parseObjectLiteral()
            EjsTokenType.FUNCTION -> parseFuncExpr()
            else -> throw syntaxError("Unexpected token '${tok.lexeme.ifEmpty { tok.type.name }}'", tok)
        }
    }

    private fun parseTemplateLiteral(): EjsExpr.TemplateLit {
        val head = expect(EjsTokenType.TEMPLATE_HEAD, "Expected template literal")
        val quasis = mutableListOf(head.lexeme)
        val exprs = mutableListOf<EjsExpr>()
        while (true) {
            exprs += parseExpression()
            val next = peek()
            when (next.type) {
                EjsTokenType.TEMPLATE_MIDDLE -> {
                    advance()
                    quasis += next.lexeme
                }
                EjsTokenType.TEMPLATE_TAIL -> {
                    advance()
                    quasis += next.lexeme
                    break
                }
                else -> throw syntaxError("Unterminated template literal expression", next)
            }
        }
        return EjsExpr.TemplateLit(quasis, exprs, head.line)
    }

    private fun parseArrayLiteral(): EjsExpr.ArrayLit {
        val lbr = advance()
        val items = mutableListOf<EjsExpr.ArrayLit.ArrayItem>()
        while (!check(EjsTokenType.RBRACKET) && !check(EjsTokenType.EOF)) {
            if (match(EjsTokenType.COMMA)) {
                items += EjsExpr.ArrayLit.ArrayItem(EjsExpr.Literal(EjsValue.Undefined, peek().line))
                continue
            }
            val isSpread = match(EjsTokenType.SPREAD)
            items += EjsExpr.ArrayLit.ArrayItem(parseAssignment(), isSpread)
            if (!match(EjsTokenType.COMMA)) break
        }
        expect(EjsTokenType.RBRACKET, "Expected ']'")
        return EjsExpr.ArrayLit(items, lbr.line)
    }

    private fun parseObjectLiteral(): EjsExpr.ObjectLit {
        val lbr = advance()
        val entries = mutableListOf<EjsExpr.ObjectLit.ObjectEntry>()
        while (!check(EjsTokenType.RBRACE) && !check(EjsTokenType.EOF)) {
            if (match(EjsTokenType.SPREAD)) {
                entries += EjsExpr.ObjectLit.ObjectEntry.Spread(parseAssignment())
                if (!match(EjsTokenType.COMMA)) break
                continue
            }

            // Optional `async` method shorthand
            if (check(EjsTokenType.ASYNC) && peekAt(1).type != EjsTokenType.COLON &&
                peekAt(1).type != EjsTokenType.COMMA && peekAt(1).type != EjsTokenType.RBRACE
            ) {
                advance()
            }

            if (match(EjsTokenType.LBRACKET)) {
                val keyExpr = parseExpression()
                expect(EjsTokenType.RBRACKET, "Expected ']' after computed property name")
                val value = if (check(EjsTokenType.LPAREN)) {
                    val params = parseParamList()
                    val body = parseBlock().statements
                    EjsExpr.FuncExpr(null, params, EjsFuncBody.Block(body), isArrow = false, line = keyExpr.line)
                } else {
                    expect(EjsTokenType.COLON, "Expected ':' after computed property name")
                    parseAssignment()
                }
                entries += EjsExpr.ObjectLit.ObjectEntry.Prop(keyExpr, null, value)
            } else {
                val keyTok = peek()
                val keyName = parsePropertyKeyName()
                val value = when {
                    match(EjsTokenType.COLON) -> parseAssignment()
                    check(EjsTokenType.LPAREN) -> {
                        val params = parseParamList()
                        val body = parseBlock().statements
                        EjsExpr.FuncExpr(keyName, params, EjsFuncBody.Block(body), isArrow = false, line = keyTok.line)
                    }
                    else -> {
                        // Shorthand `{ a }`
                        EjsExpr.Ident(keyName, keyTok.line)
                    }
                }
                entries += EjsExpr.ObjectLit.ObjectEntry.Prop(null, keyName, value)
            }

            if (!match(EjsTokenType.COMMA)) break
        }
        expect(EjsTokenType.RBRACE, "Expected '}'")
        return EjsExpr.ObjectLit(entries, lbr.line)
    }

    private fun parseFuncExpr(): EjsExpr.FuncExpr {
        val kw = expect(EjsTokenType.FUNCTION, "Expected 'function'")
        val name = if (check(EjsTokenType.IDENT)) advance().lexeme else null
        val params = parseParamList()
        val body = parseBlock().statements
        return EjsExpr.FuncExpr(name, params, EjsFuncBody.Block(body), isArrow = false, line = kw.line)
    }

    private fun parsePropertyKeyName(): String {
        val tok = advance()
        return when (tok.type) {
            EjsTokenType.STRING, EjsTokenType.NUMBER, EjsTokenType.IDENT -> tok.lexeme
            else -> if (tok.lexeme.isNotEmpty() && tok.lexeme[0].isLetter()) {
                tok.lexeme
            } else {
                throw syntaxError("Expected property name", tok)
            }
        }
    }

    private fun expectPropertyName(): String {
        val tok = advance()
        if (tok.type == EjsTokenType.IDENT || (tok.lexeme.isNotEmpty() && (tok.lexeme[0].isLetter() || tok.lexeme[0] == '_' || tok.lexeme[0] == '$'))) {
            return tok.lexeme
        }
        throw syntaxError("Expected property name after '.'", tok)
    }

    private fun expectIdentifierName(message: String): String {
        val tok = advance()
        if (tok.type == EjsTokenType.IDENT || tok.type == EjsTokenType.OF || tok.type == EjsTokenType.ASYNC) {
            return tok.lexeme
        }
        throw syntaxError(message, tok)
    }

    private fun consumeOptionalSemi() {
        if (check(EjsTokenType.SEMICOLON)) {
            advance()
            return
        }
        val next = peek()
        if (next.type == EjsTokenType.RBRACE || next.type == EjsTokenType.EOF || next.hadNewlineBefore) {
            return
        }
        // Leniently allow missing semicolon before closing keywords if line-delimited
    }

    private fun peek(): EjsToken = tokens[idx.coerceAtMost(tokens.lastIndex)]
    private fun peekAt(offset: Int): EjsToken = tokens[(idx + offset).coerceAtMost(tokens.lastIndex)]
    private fun advance(): EjsToken = tokens[idx.coerceAtMost(tokens.lastIndex)].also { if (idx < tokens.lastIndex) idx++ }
    private fun check(type: EjsTokenType): Boolean = peek().type == type
    private fun match(type: EjsTokenType): Boolean {
        if (check(type)) {
            advance()
            return true
        }
        return false
    }

    private fun expect(type: EjsTokenType, message: String): EjsToken {
        val tok = peek()
        if (tok.type == type) return advance()
        throw syntaxError("$message, got '${tok.lexeme.ifEmpty { tok.type.name }}'", tok)
    }

    private fun syntaxError(message: String, tok: EjsToken): EjsSyntaxException =
        EjsSyntaxException(message, tok.line, tok.column)
}
