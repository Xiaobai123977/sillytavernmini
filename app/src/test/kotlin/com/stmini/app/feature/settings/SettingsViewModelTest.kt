package com.stmini.app.feature.settings

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

private class MemoryAppearanceStore(var value: String = "跟随系统"): AppearanceStore { override fun read() = value; override fun write(value: String) { this.value = value } }
class SettingsViewModelTest {
 @Test fun `quick connection reports default pool save failure and skips diagnostics`() = runBlocking {
  val dir=Files.createTempDirectory("settings-pool-failure").toFile()
  try {
   var diagnosticsCalled=false
   val fake=object: LlmClient {
    override fun stream(plan: GenerationPlan, request: LlmRequest)=emptyFlow<LlmStreamEvent>()
    override suspend fun fetchModels(providerId: ProviderId)=DomainResult.Ok(emptyList<RemoteModelInfo>())
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> {
     diagnosticsCalled=true
     return DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }
   }
   val vm=SettingsViewModel(StminiAppContainer(dir, llmClientOverride=fake), MemoryAppearanceStore())
   val result=vm.saveQuickConnection(ProviderKind.OPENAI_COMPATIBLE, "https://api.example/v1", "key", "   ")
   assertTrue(result is DomainResult.Err)
   assertTrue(vm.state.value.message.orEmpty().contains("默认模型保存失败"))
   assertFalse(diagnosticsCalled)
   assertTrue(vm.state.value.message.orEmpty().contains("模型名不能为空"))
  } finally { dir.deleteRecursively() }
 }

 @Test fun `quick connection pool sampling routes validation and appearance`() = runBlocking {
  val dir=Files.createTempDirectory("settings-vm").toFile()
  try {
   val fake=object: LlmClient {
    override fun stream(plan: GenerationPlan, request: LlmRequest)=emptyFlow<LlmStreamEvent>()
    override suspend fun fetchModels(providerId: ProviderId)=DomainResult.Ok(listOf(RemoteModelInfo("model-a", "Model A")))
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?)=DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, listOf(DiagnosticStepResult("dns", true, 1, "ok"), DiagnosticStepResult("tcp_tls", true, 1, "ok"), DiagnosticStepResult("auth_models", true, 1, "ok"), DiagnosticStepResult("generation_probe", true, 1, "ok")), true))
   }
   val c=StminiAppContainer(dir, llmClientOverride=fake); val appearance=MemoryAppearanceStore(); val vm=SettingsViewModel(c, appearance)
   val saved=vm.saveQuickConnection(ProviderKind.OPENAI_COMPATIBLE, "https://api.example/v1", "key", "model-a")
   assertTrue(saved is DomainResult.Ok)
   val provider=(saved as DomainResult.Ok).value
   val unset=SamplingConfig.of(stopSequences=OptionalField.Unset)
   val e=vm.savePoolEntry(provider.id, "model-b", "B", 1, 2, true, "override", sampling=unset)
   assertTrue(e is DomainResult.Ok)
   val empty=SamplingConfig.of(stopSequences=OptionalField.Explicit.ofList(emptyList()))
   assertTrue(vm.updateSampling((e as DomainResult.Ok).value, empty) is DomainResult.Ok)
   val persisted=c.aiGatewayFacade.poolEntries.value.first { it.modelId == "model-b" }
   assertTrue(persisted.sampling.stopSequences is OptionalField.Explicit)
   assertTrue((persisted.sampling.stopSequences as OptionalField.Explicit).value.isEmpty())
   val bad=vm.updateRouting(AiRoutingConfig(false, -1, -2, 0, 0))
   assertTrue(bad is DomainResult.Err); assertEquals(4, vm.state.value.validationErrors.size)
   assertTrue(vm.updateRouting(AiRoutingConfig(false, 30, 2, 1000, 5000)) is DomainResult.Ok)
   vm.setAppearance("深色"); assertEquals("深色", appearance.read()); assertEquals("深色", vm.state.value.appearance)
  } finally { dir.deleteRecursively() }
 }
}
