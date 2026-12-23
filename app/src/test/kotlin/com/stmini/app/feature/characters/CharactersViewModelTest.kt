package com.stmini.app.feature.characters

import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class CharactersViewModelTest {
 @Test fun `import report displays detected manifest and group validation plus navigation effect`() = runBlocking {
  val dir=Files.createTempDirectory("characters-vm").toFile()
  try {
   val c=StminiAppContainer(dir); val created=(c.characterFacade.createCharacter("One") as DomainResult.Ok).value
   val vm=CharactersViewModel(c); vm.showImportedCard(CardImportResult.of(created, listOf(ImportWarning("warning", null, "notice"))))
   assertTrue(vm.state.value.importReport!!.contains("V3") || vm.state.value.importReport!!.contains("V2") || vm.state.value.importReport!!.contains("V1"))
   assertTrue(vm.state.value.importReport!!.contains("L0")); assertTrue(vm.state.value.importReport!!.contains("notice"))
   assertTrue(vm.createGroup("", listOf(created.summary.id)) is DomainResult.Err)
   assertTrue(vm.createGroup("group", emptyList()) is DomainResult.Err)
   val result=vm.createGroup("group", listOf(created.summary.id), GroupActivationStrategy.NATURAL)
   assertTrue(result is DomainResult.Ok)
   assertEquals((result as DomainResult.Ok).value.summary.id, c.chatFacade.activeSession.value?.summary?.id)
  } finally { dir.deleteRecursively() }
 }
}
