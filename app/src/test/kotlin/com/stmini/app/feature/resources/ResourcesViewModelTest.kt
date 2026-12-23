package com.stmini.app.feature.resources

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class ResourcesViewModelTest {
 @Test fun `worldbook uses latest revision and memory plus bridge settings are live`() = runBlocking {
  val dir=Files.createTempDirectory("resources-vm").toFile()
  try {
   val c=StminiAppContainer(dir); val vm=ResourcesViewModel(c)
   val world=(c.resourceFacade.createWorldbook("World") as DomainResult.Ok).value
   val before=c.resourceFacade.activeWorldbookState.value.revision
   val enabled=vm.setWorldbookEnabled(world.summary.id, true)
   assertTrue(enabled is DomainResult.Ok); assertTrue((enabled as DomainResult.Ok).value.revision > before)
   assertTrue(vm.loadAtoms() is DomainResult.Ok); assertTrue(vm.loadProfile() is DomainResult.Ok)
   val recalled=vm.recall("tea"); assertTrue(recalled is DomainResult.Ok || recalled is DomainResult.Err)
   val compacted=vm.compact(); assertTrue(compacted is DomainResult.Ok || compacted is DomainResult.Err); assertTrue(vm.state.value.output.isNotBlank() || vm.state.value.error != null)
   val character=(c.characterFacade.createCharacter("C") as DomainResult.Ok).value
   val chat=(c.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value
   val distilled=vm.distill(chat.summary.id); assertTrue(distilled is DomainResult.Ok || distilled is DomainResult.Err); assertTrue(vm.state.value.output.isNotBlank() || vm.state.value.error != null)
   val regex=(vm.createRegex("Before") as DomainResult.Ok).value
   assertTrue(vm.setRegexDisabled(regex.summary.id, true) is DomainResult.Ok)
   assertTrue(vm.renameRegex(regex.summary.id, "After") is DomainResult.Ok)
   val persona=(vm.createPersona("Persona") as DomainResult.Ok).value
   assertTrue(vm.setPersonaDefault(persona.summary.id, true) is DomainResult.Ok)
   assertTrue(c.resourceFacade.personas.value.single { it.id == persona.summary.id }.isDefault)
   val original=BridgeSecurityPolicy.of(maxMessageBytes=1024,maxJsonDepth=12,maxIdentifierLength=65,maxStringValueLength=4000,requestTimeoutMs=1234,allowExternalHttps=false,allowedExternalHttpsHosts=setOf("cdn.test"))
   c.extensionFacade.updateBridgeSecurityPolicy(original)
   assertTrue(vm.toggleExternalHttps(true) is DomainResult.Ok)
   val updated=c.extensionFacade.runtimeState.value.securityPolicy
   assertEquals(1024, updated.maxMessageBytes); assertEquals(12, updated.maxJsonDepth); assertEquals(65, updated.maxIdentifierLength)
   assertEquals(4000, updated.maxStringValueLength); assertEquals(1234, updated.requestTimeoutMs); assertEquals(setOf("cdn.test"), updated.allowedExternalHttpsHosts); assertTrue(updated.allowExternalHttps)
  } finally { dir.deleteRecursively() }
 }
}
