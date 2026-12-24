package com.stmini.core.engine.stscript

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class StscriptParserTest {
    @Test fun `parses named unnamed quoted escaped values and pipe modes`() {
        val program = StscriptParser().parse("/echo key=\"a b\" one\\|two | /upper \"hello world\" || /lower")
        assertEquals(listOf("echo", "upper", "lower"), program.commands.map { it.name })
        assertEquals("a b", (program.commands[0].namedArguments["key"] as StscriptValue.Text).value)
        assertEquals("one|two", (program.commands[0].unnamedArguments.single() as StscriptValue.Text).value)
        assertTrue(program.commands[0].injectPipe)
        assertTrue(program.commands[1].injectPipe)
        assertFalse(program.commands[2].injectPipe)
    }

    @Test fun `parses nested closures and closure named arguments`() {
        val program = StscriptParser().parse("/if true {: label=ok /pass {: /upper nested :} :}")
        val closure = program.commands.single().unnamedArguments[1] as StscriptValue.Closure
        assertEquals(listOf("label"), closure.value.argumentNames)
        assertEquals("pass", closure.value.program.commands.single().name)
        assertTrue(closure.value.program.commands.single().unnamedArguments.single() is StscriptValue.Closure)
    }

    @Test fun `rejects malformed quoting escaping and closures`() {
        assertThrows(StscriptParseException::class.java) { StscriptParser().parse("/echo \"missing") }
        assertThrows(StscriptParseException::class.java) { StscriptParser().parse("/echo dangling\\") }
        assertThrows(StscriptParseException::class.java) { StscriptParser().parse("/echo {: /pass x") }
    }

    @Test fun `bounds nested closure depth and source length cleanly`() = runBlocking {
        val nested = "/pass " + "{: /pass ".repeat(64) + "x" + " :}".repeat(64)
        val deep = StscriptExecutor().execute(nested)
        assertTrue(deep is DomainResult.Err)
        assertEquals("max_closure_depth_exceeded", (deep as DomainResult.Err).error.code)
        val longInput = StscriptExecutor().execute("x".repeat(4 * 1024 * 1024 + 1))
        assertTrue(longInput is DomainResult.Err)
        assertEquals("max_input_length_exceeded", (longInput as DomainResult.Err).error.code)
    }
}

class StscriptExecutorTest {
    @Test fun `pipe chaining and lexical shadowing work`() = runBlocking {
        val executor = StscriptExecutor()
        assertEquals("HELLO", result(executor.execute("/pass hello | /upper")))
        assertEquals("second", result(executor.execute("/let repeated first | /let repeated second | /var repeated")))
        assertEquals("outer", result(executor.execute("/let x outer | /times 1 {: /let x inner | /var x :} | /var x")))
    }

    @Test fun `if times break and return propagate values`() = runBlocking {
        val executor = StscriptExecutor()
        assertEquals("yes", result(executor.execute("/if true {: /pass yes :}")))
        assertEquals("done", result(executor.execute("/times 5 {: /break done :}")))
        assertEquals("returned", result(executor.execute("/times 2 {: /return returned :} | /pass after")))
    }

    @Test fun `unbound abort reports unsupported capability and step limit stops execution`() = runBlocking {
        val unbound = StscriptExecutor()
        val aborted = unbound.execute("/times 5 {: /abort stopped :}")
        assertTrue(aborted is DomainResult.Err)
        assertEquals("capability_unsupported", (aborted as DomainResult.Err).error.code)
        val bounded = StscriptExecutor(maxSteps = 8).execute("/while true {: /pass loop :}")
        assertTrue(bounded is DomainResult.Err)
        assertEquals("stscript_step_limit", (bounded as DomainResult.Err).error.code)
    }

    @Test fun `all upstream registrations exist and capabilities fail explicitly`() = runBlocking {
        assertEquals(100, StscriptCommandNames.upstream100.size)
        val unbound = StscriptExecutor().registry()
        assertEquals(StscriptCommandNames.upstream100, unbound.commandNames())
        assertEquals(StscriptCommandNames.upstream100, unbound.upstreamCommandNames())
        assertEquals(StscriptCommandNames.upstream100 + StscriptCommandNames.internal, unbound.executableCommandNames())
        assertTrue(StscriptCommandNames.internal.all { unbound.executor(it) != null })
        for (name in StscriptCommandNames.browserUi) {
            val response = unbound.executor(name)!!.execute(ScriptCommandContext.of(name))
            assertTrue(response is DomainResult.Err, name)
            assertEquals("capability_unsupported", (response as DomainResult.Err).error.code, name)
        }
        for (name in StscriptCommandNames.facade) {
            val response = unbound.executor(name)!!.execute(ScriptCommandContext.of(name))
            assertTrue(response is DomainResult.Err, name)
            assertEquals("capability_unsupported", (response as DomainResult.Err).error.code, name)
        }
        val unboundAbort = unbound.executor("abort")!!.execute(ScriptCommandContext.of("abort", listOf("stop")))
        assertTrue(unboundAbort is DomainResult.Err)
        val unboundAbortError = (unboundAbort as DomainResult.Err).error
        assertInstanceOf(CapabilityUnsupportedError::class.java, unboundAbortError)
        assertEquals("stscript.abort", (unboundAbortError as CapabilityUnsupportedError).capability)
        var called = ""
        val bound = StscriptExecutor(hostBridge = StscriptHostBridge { command, _ ->
            called = command
            DomainResult.Ok(ScriptExecutionResult("bound", null))
        })
        assertEquals("bound", result(bound.execute("/send hello")))
        assertEquals("send", called)
        assertEquals("bound", result(bound.execute("/abort stopped")))
        assertEquals("abort", called)
    }

    private fun result(value: DomainResult<ScriptExecutionResult>): String? = when (value) {
        is DomainResult.Ok -> value.value.output
        is DomainResult.Err -> fail("Unexpected error ${value.error.code}: ${value.error.message}")
    }
}

class StscriptVariableTest {
    @Test fun `variable commands use the scoped repository`() = runBlocking {
        val repository = MemoryVariableRepository()
        val key = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("chat"))
        val executor = StscriptExecutor(variableRepository = repository)
        val context = ScriptCommandContext.of("script", scopeKey = key)
        val first = result(executor.execute("/setvar count 1 | /incvar count | /getvar count", context))
        assertEquals("2", first)
        assertEquals("12", result(executor.execute("/addvar count 10 | /getvar count", context)))
        assertEquals("7", result(executor.execute("/setglobalvar score 7 | /getglobalvar score", context)))
        assertTrue((repository.readsByKind[VariableScopeKind.CHAT] ?: 0) >= 2)
    }

    @Test fun `variable commit conflicts and expired epochs return domain conflicts and propagate epoch`() = runBlocking {
        for (commit in listOf(
            VariableCommitResult.Conflict(VariableSnapshot(ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("chat")), 42, 1, RawJsonDocument.empty())),
            VariableCommitResult.ExpiredEpoch(43),
        )) {
            val repository = CommitResultRepository(commit)
            val context = ScriptCommandContext.of("script", scopeKey = ScopeKey.of(VariableScopeKind.CHAT, chatId = ChatId("chat")), scopeEpoch = 42)
            val outcome = StscriptExecutor(variableRepository = repository).execute("/setvar score 1", context)
            assertTrue(outcome is DomainResult.Err)
            val error = (outcome as DomainResult.Err).error
            assertEquals("conflict", error.code)
            if (commit is VariableCommitResult.ExpiredEpoch) assertEquals("expired_epoch", error.message)
            assertEquals(listOf(42L), repository.seenReadEpochs)
            assertEquals(42L, repository.seenWriteEpoch)
        }
    }

    private class CommitResultRepository(private val commit: VariableCommitResult) : ScopedVariableRepository {
        val seenReadEpochs = mutableListOf<Long>()
        var seenWriteEpoch: Long? = null
        override suspend fun read(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<VariableSnapshot> {
            seenReadEpochs += scopeEpoch
            return DomainResult.Ok(VariableSnapshot(scopeKey, scopeEpoch, 0, RawJsonDocument.empty()))
        }
        override suspend fun write(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, data: RawJsonDocument): DomainResult<VariableCommitResult> {
            seenWriteEpoch = scopeEpoch
            return DomainResult.Ok(commit)
        }
        override suspend fun patch(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, patch: RawJsonDocument) = write(scopeKey, scopeEpoch, baseRevision, patch)
    }

    private fun result(value: DomainResult<ScriptExecutionResult>): String? = when (value) {
        is DomainResult.Ok -> value.value.output
        is DomainResult.Err -> fail("Unexpected error ${value.error.code}: ${value.error.message}")
    }

    private class MemoryVariableRepository : ScopedVariableRepository {
        private val values = linkedMapOf<VariableScopeKind, MutableMap<String, kotlinx.serialization.json.JsonElement>>()
        private val revisions = linkedMapOf<VariableScopeKind, Long>()
        val readsByKind = linkedMapOf<VariableScopeKind, Int>()
        override suspend fun read(scopeKey: ScopeKey, scopeEpoch: Long): DomainResult<VariableSnapshot> {
            readsByKind[scopeKey.kind] = (readsByKind[scopeKey.kind] ?: 0) + 1
            val kindValues = values.getOrPut(scopeKey.kind) { linkedMapOf() }
            return DomainResult.Ok(VariableSnapshot(scopeKey, scopeEpoch, revisions[scopeKey.kind] ?: 0, RawJsonDocument.fromJsonObject(JsonObject(kindValues))))
        }
        override suspend fun write(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, data: RawJsonDocument): DomainResult<VariableCommitResult> {
            val current = revisions[scopeKey.kind] ?: 0
            if (current != baseRevision) return DomainResult.Err(DomainError.Conflict.of("variables", scopeKey.kind.name, setOf("revision"), "conflict"))
            val objectData = data.root as JsonObject
            values[scopeKey.kind] = objectData.toMutableMap()
            revisions[scopeKey.kind] = current + 1
            return DomainResult.Ok(VariableCommitResult.Committed(VariableSnapshot(scopeKey, scopeEpoch, current + 1, data)))
        }
        override suspend fun patch(scopeKey: ScopeKey, scopeEpoch: Long, baseRevision: Long, patch: RawJsonDocument): DomainResult<VariableCommitResult> = write(scopeKey, scopeEpoch, baseRevision, patch)
    }
}
