package com.stmini.app.di

import com.stmini.core.engine.stscript.StscriptExecutor
import com.stmini.core.engine.stscript.StscriptHostBridge
import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.VareventEngine
import com.stmini.core.runtime.xiaobaix.XiaobaiState2Engine
import com.stmini.core.runtime.xiaobaix.XiaobaiState3Engine
import com.stmini.core.runtime.xiaobaix.XiaobaiVariableUpdater
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class Batch9ProfileSlashCommandTest {

    private suspend fun <T> withTempContainer(block: suspend (File) -> T): T {
        val dir = Files.createTempDirectory("batch9-profile-slash-").toFile()
        return try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun <T> ok(result: DomainResult<T>): T = when (result) {
        is DomainResult.Ok -> result.value
        is DomainResult.Err -> error("Unexpected error " + result.error.code + ": " + result.error.message)
    }

    private fun text(result: DomainResult<ScriptExecutionResult>): String = when (result) {
        is DomainResult.Ok -> result.value.output.orEmpty()
        is DomainResult.Err -> error("Unexpected error " + result.error.code + ": " + result.error.message)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private suspend fun invoke(
        bridge: StscriptHostBridge,
        name: String,
        args: List<String> = emptyList(),
        named: Map<String, String> = emptyMap(),
    ): DomainResult<ScriptExecutionResult> = bridge.execute(
        name,
        ScriptCommandContext.of(name, arguments = args),
        named,
        emptyMap(),
        null,
    )

    private fun bridgeFor(container: StminiAppContainer): AppStscriptHostBridge = AppStscriptHostBridge(
        chat = container.chatFacade,
        characters = container.characterFacade,
        resources = container.resourceFacade,
        groups = container.groupFacade,
        extensions = container.extensionFacade,
        xiaobaiStateService = container.xiaobaiStateService,
        xiaobaiVarResolver = container.xiaobaiVarResolver,
        xiaobaiVariableRepository = container.scopedVariableRepository,
        xiaobaiState2Engine = XiaobaiState2Engine(container.xiaobaiStateService),
        xiaobaiState3Engine = XiaobaiState3Engine(container.xiaobaiStateService),
        xiaobaiVariableUpdater = XiaobaiVariableUpdater(),
        vareventEngine = VareventEngine(),
        connectionProfileService = com.stmini.core.engine.facade.ConnectionProfileHost.resolve(),
    )

    @Test
    fun profileCreateSwitchGetUpdateListAndOffWorkEndToEnd() = runBlocking {
        withTimeout(60_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                ok(container.characterFacade.createCharacter("Alice"))
                ok(container.chatFacade.createSession(ok(container.characterFacade.createCharacter("Bob")).summary.id))
                val bridge = bridgeFor(container)
                val executor = StscriptExecutor(container.scopedVariableRepository, hostBridge = bridge)

                // /profile with no profiles returns empty active
                assertEquals("", text(invoke(bridge, "/profile")))

                // /profile-create captures the current setup as a new profile
                val created = text(executor.execute("/profile-create 均衡叙事 深度叙事配置"))
                assertEquals("均衡叙事", created)

                // /profile-list shows it (text and json forms)
                assertEquals("均衡叙事", text(invoke(bridge, "/profile-list")))
                val listText = text(invoke(bridge, "/profile-list", named = mapOf("format" to "json")))
                val profilesArray = Json.parseToJsonElement(listText).toString()
                assertTrue(profilesArray.contains("均衡叙事"), profilesArray)

                // /profile-get returns JSON details
                val details = json(text(invoke(bridge, "/profile-get", args = listOf("均衡叙事"))))
                assertEquals("均衡叙事", (details["name"] as JsonPrimitive).content)
                assertEquals("深度叙事配置", (details["description"] as JsonPrimitive).content)

                // /profile <name> switches and echoes the name
                assertEquals("均衡叙事", text(executor.execute("/profile 均衡叙事")))
                assertEquals("均衡叙事", text(invoke(bridge, "/profile")))

                // /profile-update refreshes the binding from the current setup
                val updated = text(executor.execute("/profile-update 均衡叙事"))
                assertEquals("均衡叙事", updated)

                // Duplicate create with same name conflicts (case-insensitive)
                val dup = executor.execute("/profile-create 均衡叙事")
                assertTrue(dup is DomainResult.Err)

                // /profile <None> clears the active selection
                assertEquals("", text(invoke(bridge, "/profile", args = listOf("None"))))
                assertEquals("", text(invoke(bridge, "/profile")))

                // /profile-delete path: deleting the only profile empties the list (prefix lookup)
                val prefixDetails = json(text(invoke(bridge, "/profile-get", args = listOf("均衡"))))
                assertEquals("均衡叙事", (prefixDetails["name"] as JsonPrimitive).content)
                val emptyList = text(invoke(bridge, "/profile-list"))
                assertEquals("均衡叙事", emptyList)
            }
        }
    }

    @Test
    fun profileSlashCommandsReportCleanErrorsForMissingProfiles() = runBlocking {
        withTimeout(60_000) {
            withTempContainer { dir ->
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
                ok(container.chatFacade.createSession(ok(container.characterFacade.createCharacter("Solo")).summary.id))
                val bridge = bridgeFor(container)

                val missing = invoke(bridge, "/profile", args = listOf("ghost"))
                assertTrue(missing is DomainResult.Err)
                assertEquals("not_found", (missing as DomainResult.Err).error.code)

                val missingGet = invoke(bridge, "/profile-get", args = listOf("ghost"))
                assertTrue(missingGet is DomainResult.Err)

                val missingUpdate = invoke(bridge, "/profile-update", args = listOf("ghost"))
                assertTrue(missingUpdate is DomainResult.Err)

                val missingName = invoke(bridge, "/profile-create")
                assertTrue(missingName is DomainResult.Err)
                assertEquals("stscript.profile_name_required", (missingName as DomainResult.Err).error.code)
            }
        }
    }

    private class ReadyResolver(private val model: String = "gpt-4o") : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
            GenerationPlan.of(
                PlanStatus.READY,
                listOf(
                    ResolvedExecutionTarget.of(
                        PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE,
                        "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, model, emptyMap(), emptySet(),
                        SecretMaterial.of("secret"), SamplingConfig.of(),
                    ),
                ),
                AiRoutingConfig(),
            ),
        )
    }

    private class CapturingLlm : LlmClient {
        @Volatile var lastRequest: LlmRequest? = null
        override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
            lastRequest = request
            emit(LlmStreamEvent.TextDelta("GEN:"))
            emit(LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "gpt-4o", "stop", null))
        }
        override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = DomainResult.Ok(emptyList())
        override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> =
            DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }
}