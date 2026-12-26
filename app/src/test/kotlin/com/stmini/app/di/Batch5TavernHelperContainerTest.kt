package com.stmini.app.di

import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.model.*
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch5TavernHelperContainerTest {
    @Test
    fun `authenticated bridge routes runtime data generation and raw imports end to end`() = runBlocking {
        withTimeout(20_000) {
            val dir = Files.createTempDirectory("batch5-tavern-container-").toFile()
            try {
                val llm = RecordingLlm()
                val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = llm)
                val character = (container.characterRepository.create("Alice", mapOf(
                    "description" to JsonPrimitive("char desc"),
                    "personality" to JsonPrimitive("calm"),
                    "first_mes" to JsonPrimitive("hello"),
                )) as DomainResult.Ok).value
                val chatId = ChatId("chat-b5")
                val snapshot = ChatSessionSnapshot.of(
                    ChatSessionSummary(chatId, character.summary.id, null, "Bridge Chat", 2, 0, 0),
                    listOf(
                        ChatMessage.of(MessageId("m0"), "user", "user", null, "hi there", listOf("hi there"), 0, false, 0, RawJsonDocument.empty()),
                        ChatMessage.of(MessageId("m1"), "assistant", "assistant", null, "hello back", listOf("hello back"), 0, false, 0, RawJsonDocument.empty()),
                    ),
                    null,
                    emptyList(),
                )
                assertTrue(container.chatRepository.save(snapshot.copyForTest(), null) is DomainResult.Ok)
                assertTrue(container.chatFacade.openSession(chatId) is DomainResult.Ok)

                val bridge = container.webViewBridge
                val spec = FrameRegistration.of(
                    "frame-b5", FrameKind.MESSAGE_FRAME, "https://appassets.androidplatform.net", 11,
                    chatId = chatId, requestedCapabilities = setOf("tavern.generate"),
                )
                val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
                assertTrue(bridge.bindWindowProxy(spec.frameId, "proxy-b5"))
                val auth = BridgeAuthContext.of("proxy-b5", spec.runtimeId, spec.frameId, handle.frameToken, "https://appassets.androidplatform.net", handle.tokenGeneration)
                suspend fun call(method: String, params: String = "{}", baseRevision: Long = 0): BridgeResponseEnvelope {
                    val payload = "{\"requestId\":\"r-" + method + "\",\"frameId\":\"frame-b5\",\"scopeEpoch\":11,\"baseRevision\":" + baseRevision + ",\"method\":\"" + method + "\",\"params\":" + params + "}"
                    return bridge.handleAuthenticatedMessage(auth, payload.toByteArray())
                }

                // Runtime injections bridge to Batch 4 StscriptPromptInjectionStore by chat.
                val injected = call("tavern.runtime.injectPrompts", "{\"prompts\":[{\"id\":\"th-bridge-1\",\"content\":\"injected {{char}}\",\"position\":\"in_chat\",\"depth\":2,\"role\":\"user\",\"should_scan\":true}]}")
                assertEquals(BridgeResponseStatus.OK, injected.status, injected.errorMessage ?: "")
                val storedInjections = StscriptPromptInjectionStore.shared.list(chatId.value)
                assertEquals(1, storedInjections.size)
                assertEquals("th-bridge-1", storedInjections[0].id)
                assertEquals("user", storedInjections[0].role)
                assertEquals(true, storedInjections[0].scan)
                val macro = call("tavern.runtime.substitudeMacros", "{\"text\":\"{{char}} says hi to {{user}}\"}")
                assertEquals(BridgeResponseStatus.OK, macro.status)
                assertEquals("Alice says hi to You", macro.payload?.root?.jsonPrimitive?.content)
                val version = call("tavern.runtime.getTavernHelperVersion")
                assertEquals("4.8.0", version.payload?.root?.jsonPrimitive?.content)

                // Data API: character / preset / persona / regex.
                val currentCharacter = call("tavern.data.getCharacter", "{\"name\":\"current\"}")
                assertEquals(BridgeResponseStatus.OK, currentCharacter.status, currentCharacter.errorMessage ?: "")
                assertEquals("Alice", (currentCharacter.payload?.root as JsonObject)["name"]!!.jsonPrimitive.content)
                assertEquals("char desc", (currentCharacter.payload?.root as JsonObject)["description"]!!.jsonPrimitive.content)
                val presetCreated = call("tavern.data.createPreset", "{\"name\":\"BridgePreset\",\"preset\":{\"settings\":{\"temperature\":0.4},\"prompts\":[{\"id\":\"main\",\"content\":\"base\"}]}}")
                assertEquals(BridgeResponseStatus.OK, presetCreated.status, presetCreated.errorMessage ?: "")
                val loaded = call("tavern.data.loadPreset", "{\"name\":\"BridgePreset\"}")
                assertEquals(true, loaded.payload?.root?.jsonPrimitive?.boolean)
                val loadedName = call("tavern.data.getLoadedPresetName")
                assertEquals("BridgePreset", loadedName.payload?.root?.jsonPrimitive?.content)
                val presetPrompts = call("tavern.data.setPresetPrompts", "{\"name\":\"BridgePreset\",\"prompts\":[{\"id\":\"main\",\"content\":\"updated\"}]}")
                assertEquals(BridgeResponseStatus.OK, presetPrompts.status, presetPrompts.errorMessage ?: "")
                val readPreset = call("tavern.data.getPreset", "{\"name\":\"BridgePreset\"}")
                assertEquals("updated", ((readPreset.payload?.root as JsonObject)["prompts"]!!.jsonArray[0].jsonObject)["content"]!!.jsonPrimitive.content)
                val personaSet = call("tavern.data.setPersona", "{\"name\":\"UserOne\",\"persona\":{\"description\":\"persona desc\",\"depth\":3}}")
                assertEquals(BridgeResponseStatus.OK, personaSet.status, personaSet.errorMessage ?: "")
                assertEquals("persona desc", (personaSet.payload?.root as JsonObject)["description"]!!.jsonPrimitive.content)

                // Worldbook raw import + binding + lorebook entries.
                val importedWorldbook = call("tavern.runtime.importRawWorldbook", "{\"name\":\"BridgeBook\",\"content\":{\"entries\":{}}}")
                assertEquals(true, importedWorldbook.payload?.root?.jsonPrimitive?.boolean)
                val rebound = call("tavern.worldbook.rebindCharWorldbooks", "{\"character_id\":\"" + character.summary.id.value + "\",\"char_worldbooks\":{\"primary\":\"BridgeBook\",\"additional\":[]}}")
                assertEquals(BridgeResponseStatus.OK, rebound.status, rebound.errorMessage ?: "")
                val charBook = call("tavern.worldbook.getCharWorldbookNames", "{\"character_id\":\"" + character.summary.id.value + "\"}")
                assertEquals("BridgeBook", (charBook.payload?.root as JsonObject)["primary"]!!.jsonPrimitive.content)
                val createdEntries = call("tavern.worldbook.createLorebookEntries", "{\"worldbook_name\":\"BridgeBook\",\"entries\":[{\"comment\":\"E1\",\"content\":\"entry body\",\"keys\":[\"key\"]}]}")
                assertEquals(BridgeResponseStatus.OK, createdEntries.status, createdEntries.errorMessage ?: "")
                val newUid = (createdEntries.payload?.root as JsonObject)["new_uids"]!!.jsonArray[0].jsonPrimitive.int
                val entryList = call("tavern.worldbook.getLorebookEntries", "{\"worldbook_name\":\"BridgeBook\"}")
                assertTrue(entryList.payload?.root!!.jsonArray.any { it.jsonObject["uid"]?.jsonPrimitive?.int == newUid && it.jsonObject["content"]?.jsonPrimitive?.content == "entry body" })

                // Raw regex import and formatting through data service.
                val importedRegex = call("tavern.runtime.importRawTavernRegex", "{\"name\":\"BridgeRegex\",\"content\":\"{\\\"findRegex\\\":\\\"/cat/gi\\\",\\\"replaceString\\\":\\\"dog\\\",\\\"placement\\\":[1,2],\\\"markdownOnly\\\":true,\\\"promptOnly\\\":true}\"}")
                assertEquals(true, importedRegex.payload?.root?.jsonPrimitive?.boolean, importedRegex.errorMessage ?: "")
                val regexList = call("tavern.data.getTavernRegexes", "{\"option\":{\"type\":\"global\"}}")
                assertEquals(BridgeResponseStatus.OK, regexList.status, regexList.errorMessage ?: "")
                assertTrue(regexList.payload!!.root.jsonArray.any { it.jsonObject["script_name"]!!.jsonPrimitive.content == "BridgeRegex" })
                val formatted = call("tavern.data.formatAsTavernRegexedString", "{\"text\":\"cat\",\"source\":\"user_input\",\"destination\":\"prompt\"}")
                assertEquals("dog", formatted.payload?.root?.jsonPrimitive?.content)

                // Generate: uses chat context, returns streamed text, records generation id and forwards events.
                val generated = call("tavern.generate", "{\"user_input\":\"ping\",\"generation_id\":\"g-bridge\",\"should_stream\":true}")
                assertEquals(BridgeResponseStatus.OK, generated.status, generated.errorMessage ?: "")
                assertEquals("delta", generated.payload?.root?.jsonPrimitive?.content)
                val generateRequest = llm.requests.last()
                val systemContent = generateRequest.messages.first { it.role == "system" }.content
                assertTrue(systemContent.contains("char desc"), "system prompt missing character description: " + systemContent)
                assertTrue(systemContent.contains("calm"))
                assertEquals("ping", generateRequest.messages.last { it.role == "user" }.content)
                assertTrue(generateRequest.messages.any { it.role == "user" && it.content == "hi there" })
                assertTrue(generateRequest.messages.any { it.role == "assistant" && it.content == "hello back" })
                assertTrue(generateRequest.stream)
                assertEquals("g-bridge", call("tavern.runtime.getLastGenerationId").payload?.root?.jsonPrimitive?.content)

                // GenerateRaw + custom_api builds an independent plan and prompt list.
                llm.requests.clear()
                llm.plans.clear()
                val rawGenerated = call("tavern.generateRaw", "{\"generation_id\":\"raw-bridge\",\"system_prompt\":\"SYS\",\"ordered_prompts\":[{\"role\":\"user\",\"content\":\"Q\"}],\"custom_api\":{\"apiurl\":\"https://custom.example.test/v1\",\"key\":\"secret-key\",\"model\":\"custom-model\",\"source\":\"openai\"}}")
                assertEquals(BridgeResponseStatus.OK, rawGenerated.status, rawGenerated.errorMessage ?: "")
                assertEquals("delta", rawGenerated.payload?.root?.jsonPrimitive?.content)
                val rawRequest = llm.requests.last()
                assertEquals(listOf("system", "user"), rawRequest.messages.map { it.role })
                assertEquals(listOf("SYS", "Q"), rawRequest.messages.map { it.content })
                val rawPlan = llm.plans.last()
                assertEquals(PlanStatus.READY, rawPlan.status)
                val target = rawPlan.targets.single()
                assertEquals("https://custom.example.test/v1", target.baseUrl)
                assertEquals("custom-model", target.modelId)
                assertEquals("secret-key", target.apiKey.unsafeReveal())
                assertEquals(ProviderKind.OPENAI_COMPATIBLE, target.providerKind)

                // Raw character import (JSON card base64) via host repository.
                val cardJson = "{\"spec\":\"chara_card_v3\",\"spec_version\":\"3.0\",\"data\":{\"name\":\"RawCard\",\"description\":\"raw\"}}"
                val cardBase64 = java.util.Base64.getEncoder().encodeToString(cardJson.toByteArray(Charsets.UTF_8))
                val importedCharacter = call("tavern.runtime.importRawCharacter", "{\"name\":\"RawCard\",\"content\":\"data:application/json;base64," + cardBase64 + "\"}")
                assertEquals(BridgeResponseStatus.OK, importedCharacter.status, importedCharacter.errorMessage ?: "")
                assertEquals(true, (importedCharacter.payload?.root as JsonObject)["imported"]!!.jsonPrimitive.boolean)
                assertTrue(container.characterRepository.characters.value.any { it.name == "RawCard" })

                // Cleanup shared injection store so other tests stay isolated.
                StscriptPromptInjectionStore.shared.flush(chatId.value)
            } finally {
                dir.deleteRecursively()
            }
        }
        Unit
    }

    private fun ChatSessionSnapshot.copyForTest(): ChatSessionSnapshot = ChatSessionSnapshot.of(
        ChatSessionSummary(summary.id, summary.characterId, summary.groupId, summary.title, messages.size, 0, 0),
        messages, activePersonaId, boundWorldbookIds, integritySlug, chatMetadata,
    )

    private class ReadyResolver : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
            GenerationPlan.of(
                PlanStatus.READY,
                listOf(
                    ResolvedExecutionTarget.of(
                        PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE,
                        "https://example.test", OpenAiWireMode.CHAT_COMPLETIONS, "gpt-4o", emptyMap(), emptySet(),
                        SecretMaterial.of("secret"), SamplingConfig.of(),
                    ),
                ),
                AiRoutingConfig(),
            ),
        )
    }

    private class RecordingLlm : LlmClient {
        val requests = mutableListOf<LlmRequest>()
        val plans = mutableListOf<GenerationPlan>()
        override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
            plans += plan
            requests += request
            emit(LlmStreamEvent.TextDelta("del"))
            emit(LlmStreamEvent.TextDelta("ta"))
            emit(LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), plan.targets.firstOrNull()?.modelId ?: "gpt-4o", "stop", null))
        }
        override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = DomainResult.Ok(emptyList())
        override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> =
            DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }
}
