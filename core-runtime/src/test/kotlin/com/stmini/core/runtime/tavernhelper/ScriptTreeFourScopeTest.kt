package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ScriptTreeFourScopeTest {
    private fun raw(json: String): RawJsonDocument = RawJsonDocument.fromJsonString(json)

    private fun scriptJson(
        id: String,
        name: String = id,
        enabled: Boolean = true,
        content: String = "console.log('$id')",
        info: String = "",
        button: String? = null,
    ): String {
        val buttonPart = if (button == null) "" else ",\"button\":$button"
        return """{"type":"script","id":"$id","name":"$name","enabled":$enabled,"info":"$info","content":"$content"$buttonPart}"""
    }

    @Test
    fun `four dimensions store independently and keep revision conflicts`() = runBlocking {
        withTimeout(10_000) {
            val repo = ScriptTreeRepository(ExtensionDocumentStoreImpl())
            val scopes = listOf(
                ScriptScope.global() to "g1",
                ScriptScope.character("c1") to "ch1",
                ScriptScope.preset("p1") to "pr1",
                ScriptScope.worldbook("w1") to "wb1",
            )
            for ((scope, id) in scopes) {
                val committed = repo.replaceTrees(scope, listOf(raw(scriptJson(id))), 0L)
                assertTrue(committed is DomainResult.Ok)
                assertTrue((committed as DomainResult.Ok).value is VariableCommitResult.Committed)
                val trees = (repo.readTrees(scope) as DomainResult.Ok).value
                assertEquals(listOf(id), trees.mapNotNull { ScriptEntry.fromJson(it.root)?.id })
            }
            // Replacing with an outdated revision reports Conflict instead of clobbering.
            val conflict = repo.replaceTrees(ScriptScope.global(), listOf(raw(scriptJson("g2"))), 0L)
            assertTrue((conflict as DomainResult.Ok).value is VariableCommitResult.Conflict)
            assertEquals(1L, (repo.readScopeDocument(ScriptScope.global()) as DomainResult.Ok).value.revision)

            // Patching one scope never touches other dimensions.
            val patched = repo.patchScript(ScriptScope.character("c1"), "ch1", raw("""{"enabled":false,"info":"updated"}"""), 1L)
            assertTrue((patched as DomainResult.Ok).value is VariableCommitResult.Committed)
            val charEntry = ScriptEntry.fromJson((repo.readTrees(ScriptScope.character("c1")) as DomainResult.Ok).value.single().root)!!
            assertFalse(charEntry.enabled)
            assertEquals("updated", charEntry.info)
            assertEquals("console.log('ch1')", charEntry.content)
            assertTrue((repo.readTrees(ScriptScope.preset("p1")) as DomainResult.Ok).value.single().root.toString().contains("pr1"))
            assertTrue((repo.readTrees(ScriptScope.worldbook("w1")) as DomainResult.Ok).value.single().root.toString().contains("wb1"))
            assertEquals(1L, (repo.readScopeDocument(ScriptScope.global()) as DomainResult.Ok).value.revision)
        }
    }

    @Test
    fun `embedded character preset and worldbook scripts import into scoped trees`() = runBlocking {
        withTimeout(10_000) {
            val repo = ScriptTreeRepository(ExtensionDocumentStoreImpl())
            val card = raw("""{"data":{"name":"Hero","extensions":{"tavern_helper":{"scripts":[${scriptJson("card-s1")}]},"th_scripts":["/echo legacy"]}}}""")
            val cardImported = repo.importCharacterCardScripts("c1", card, 0L)
            assertTrue((cardImported as DomainResult.Ok).value is VariableCommitResult.Committed)
            assertEquals("card-s1", ScriptEntry.fromJson((repo.readTrees(ScriptScope.character("c1")) as DomainResult.Ok).value.single().root)?.id)
            // Existing card helpers remain lossless.
            assertEquals(1, repo.readCard(card).trees.size)
            assertEquals(1, repo.readCard(card).legacy.size)

            val preset = raw("""{"name":"My Preset","extensions":{"tavern_helper":{"scripts":[${scriptJson("preset-s1")}]}}}""")
            val presetImported = repo.importEmbeddedScripts(ScriptScope.preset("p1"), preset, 0L)
            assertTrue((presetImported as DomainResult.Ok).value is VariableCommitResult.Committed)
            assertEquals("preset-s1", ScriptEntry.fromJson((repo.readTrees(ScriptScope.preset("p1")) as DomainResult.Ok).value.single().root)?.id)

            val scriptEntry = scriptJson(
                id = "wb-s1",
                button = """{"enabled":true,"buttons":[{"name":"探索","visible":true}]}""",
            )
            val worldbook = raw("""{"entries":[{"uid":1,"comment":"[script]","content":${JsonPrimitive("\n[$scriptEntry]\n")}}]}""")
            val wbImported = repo.importEmbeddedScripts(ScriptScope.worldbook("w1"), worldbook, 0L)
            assertTrue((wbImported as DomainResult.Ok).value is VariableCommitResult.Committed)
            val wbEntry = ScriptEntry.fromJson((repo.readTrees(ScriptScope.worldbook("w1")) as DomainResult.Ok).value.single().root)!!
            assertEquals("wb-s1", wbEntry.id)
            assertEquals(listOf(ScriptButtonItem("探索", true)), wbEntry.button.buttons)

            val boundWorldbook = raw("""{"entries":[{"uid":2,"extra":{"tavern_helper":{"scripts":[${scriptJson("wb-bound")}]}}}]}""")
            assertTrue(repo.importEmbeddedScripts(ScriptScope.worldbook("w2"), boundWorldbook, 0L) is DomainResult.Ok)
            assertEquals("wb-bound", ScriptEntry.fromJson((repo.readTrees(ScriptScope.worldbook("w2")) as DomainResult.Ok).value.single().root)?.id)
        }
    }

    @Test
    fun `resolve active scripts follows deterministic merge order enabled folders and dedupe`() = runBlocking {
        withTimeout(10_000) {
            val repo = ScriptTreeRepository(ExtensionDocumentStoreImpl())
            val globalTrees = listOf(
                raw(scriptJson("g1", content = "global-1")),
                raw(scriptJson("dup", content = "global-dup")),
                raw(scriptJson("off", enabled = false, content = "disabled")),
                raw("""{"type":"folder","id":"folder-on","enabled":true,"scripts":[${scriptJson("fc1", content = "folder-child")},${scriptJson("fc-off", enabled = false)}]}"""),
                raw("""{"type":"folder","id":"folder-off","enabled":false,"scripts":[${scriptJson("hidden-child", content = "hidden")}]}"""),
            )
            assertTrue(repo.replaceTrees(ScriptScope.global(), globalTrees, 0L) is DomainResult.Ok)
            val presetTrees = listOf(
                raw(scriptJson("dup", content = "preset-dup")),
                raw(scriptJson("p1", content = "preset-1")),
            )
            assertTrue(repo.replaceTrees(ScriptScope.preset("p1"), presetTrees, 0L) is DomainResult.Ok)
            val charTrees = listOf(raw(scriptJson("c1", content = "character-1")))
            assertTrue(repo.replaceTrees(ScriptScope.character("c1"), charTrees, 0L) is DomainResult.Ok)
            val wbTrees = listOf(raw(scriptJson("c1", content = "worldbook-dup")), raw(scriptJson("w1", content = "worldbook-1")))
            assertTrue(repo.replaceTrees(ScriptScope.worldbook("w1"), wbTrees, 0L) is DomainResult.Ok)
            assertTrue(repo.replaceTrees(ScriptScope.worldbook("w2"), listOf(raw(scriptJson("w2", content = "worldbook-2"))), 0L) is DomainResult.Ok)

            val resolved = (repo.resolveActiveScripts(
                characterId = "c1",
                presetId = "p1",
                worldbookIds = listOf("w1", "w2"),
            ) as DomainResult.Ok).value
            assertEquals(listOf("g1", "dup", "fc1", "p1", "c1", "w1", "w2"), resolved.map { it.id })
            assertEquals("global-dup", resolved.first { it.id == "dup" }.content)
            assertEquals("character-1", resolved.first { it.id == "c1" }.content)
            assertEquals(ScriptDimension.GLOBAL, resolved.first { it.id == "g1" }.scope.dimension)
            assertEquals(ScriptDimension.CHARACTER, resolved.first { it.id == "c1" }.scope.dimension)
            assertEquals(ScriptDimension.WORLDBOOK, resolved.first { it.id == "w2" }.scope.dimension)
            assertFalse(resolved.any { it.id == "off" || it.id == "fc-off" || it.id == "hidden-child" })

            // When stored character scripts are empty, embedded card trees are used as the character dimension.
            val embedded = listOf(raw(scriptJson("card-only", content = "from-card")))
            val fallback = (repo.resolveActiveScripts(
                characterId = "c2",
                presetId = "p1",
                worldbookIds = emptyList(),
                embeddedCharacterTrees = embedded,
            ) as DomainResult.Ok).value
            assertTrue(fallback.any { it.id == "card-only" && it.scope == ScriptScope.character("c2") })
        }
    }

    @Test
    fun `visible buttons respect button config visibility and getButtonEvent naming`() = runBlocking {
        withTimeout(10_000) {
            assertEquals(0, ScriptTreeRepository.jsStringHash(""))
            assertEquals(97, ScriptTreeRepository.jsStringHash("a"))
            assertEquals(97 * 31 + 98, ScriptTreeRepository.jsStringHash("ab"))
            assertEquals("script-1_${ScriptTreeRepository.jsStringHash("攻击")}", ScriptTreeRepository.scriptButtonEventName("script-1", "攻击"))

            val repo = ScriptTreeRepository(ExtensionDocumentStoreImpl())
            val globalTrees = listOf(
                raw(scriptJson(
                    id = "s1",
                    name = "战斗",
                    button = """{"enabled":true,"buttons":[{"name":"攻击","visible":true},{"name":"隐藏","visible":false},{"name":"防御","visible":true}]}""",
                )),
                raw(scriptJson(
                    id = "s2",
                    button = """{"enabled":false,"buttons":[{"name":"禁用栏","visible":true}]}""",
                )),
                raw(scriptJson(
                    id = "s3",
                    button = """{"enabled":true,"buttons":[{"name":"  ","visible":true}]}""",
                )),
            )
            assertTrue(repo.replaceTrees(ScriptScope.global(), globalTrees, 0L) is DomainResult.Ok)
            val buttons = (repo.resolveVisibleButtons() as DomainResult.Ok).value
            assertEquals(listOf("攻击", "防御"), buttons.map { it.name })
            assertEquals(listOf(ScriptTreeRepository.scriptButtonEventName("s1", "攻击"), ScriptTreeRepository.scriptButtonEventName("s1", "防御")), buttons.map { it.eventName })
            assertEquals(ScriptDimension.GLOBAL, buttons.first().scope.dimension)
            assertTrue(buttons.all { it.scriptId == "s1" })
        }
    }

    @Test
    fun `json import export round trips buttons info folders and unknown fields`() = runBlocking {
        withTimeout(10_000) {
            val repo = ScriptTreeRepository(ExtensionDocumentStoreImpl())
            val input = raw("""[
                {"type":"script","id":"s1","name":"Alpha","enabled":true,"info":"note","content":"run()","button":{"enabled":true,"buttons":[{"name":"Go","visible":true},{"name":"Hidden","visible":false}]},"data":{"x":1},"unknown":{"keep":"yes"}},
                {"type":"folder","id":"f1","name":"Folder","enabled":true,"icon":"fa-folder","scripts":[{"type":"script","id":"nested","name":"Nested","enabled":false,"content":"n()"}]}
            ]""")
            val imported = repo.importScopeJson(ScriptScope.preset("p-json"), input, 0L)
            assertTrue((imported as DomainResult.Ok).value is VariableCommitResult.Committed)
            val exported = (repo.exportScopeJson(ScriptScope.preset("p-json")) as DomainResult.Ok).value
            val entries = ScriptTreeRepository.decodeScriptJson(exported.root)
            assertEquals(2, entries.size)
            val first = entries.first()
            assertEquals("s1", first.id)
            assertEquals("note", first.info)
            assertEquals(listOf(ScriptButtonItem("Go", true), ScriptButtonItem("Hidden", false)), first.button.buttons)
            assertTrue(first.button.enabled)
            val firstObj = first.toJsonObject()
            assertEquals("yes", ((firstObj["unknown"] as JsonObject)["keep"] as JsonPrimitive).content)
            assertEquals("1", (((firstObj["data"] as JsonObject)["x"]) as JsonPrimitive).content)
            val folder = entries.last()
            assertTrue(folder.isFolder)
            assertEquals("fa-folder", (folder.raw?.get("icon") as? JsonPrimitive)?.content)
            assertEquals(listOf("nested"), folder.flattenLeaves().map { it.id })

            val withoutButton = ScriptTreeRepository.encodeScriptJson(entries, includeButton = false, includeData = false)
            assertFalse(withoutButton.root.toString().contains("\"button\""))
            assertFalse(withoutButton.root.toString().contains("\"data\""))
            assertTrue(withoutButton.root.toString().contains("unknown"))

            val objectForm = raw("""{"scripts":[{"type":"script","id":"from-object","enabled":true,"content":"x"}]}""")
            val importedObject = repo.importScopeJson(ScriptScope.worldbook("wb-json"), objectForm, 0L)
            assertTrue((importedObject as DomainResult.Ok).value is VariableCommitResult.Committed)
            val wbEntries = ScriptTreeRepository.decodeScriptJson((repo.exportScopeJson(ScriptScope.worldbook("wb-json")) as DomainResult.Ok).value.root)
            assertEquals(listOf("from-object"), wbEntries.map { it.id })

            val invalid = repo.importScopeJson(ScriptScope.global(), raw("\"not-a-script\""), 0L)
            assertTrue(invalid is DomainResult.Err)
        }
    }
}
