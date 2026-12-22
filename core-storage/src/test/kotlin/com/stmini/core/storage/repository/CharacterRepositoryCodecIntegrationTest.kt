package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.codec.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CharacterRepositoryCodecIntegrationTest {
    private class TestClock : Clock { override fun nowEpochMs() = 7L }
    private class TestIds : IdGenerator { private var value = 0; override fun nextId(prefix: String) = "$prefix-${++value}"; override fun nextToken(bytes: Int) = "token" }

    @Test fun `imports patches reloads and exports every container format`() = runBlocking {
        val directory = Files.createTempDirectory("character-codec-repository").toFile()
        val clock = TestClock()
        val ids = TestIds()
        val json = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"before","creator":"Creator","tags":[],"description":"d","personality":"p","scenario":"s","first_mes":"f","mes_example":"m","creator_notes":"notes","system_prompt":"system","post_history_instructions":"post","alternate_greetings":[],"character_version":"1","extensions":{},"character_book":null}}""".toByteArray()
        val charx = zip("card.json" to json, "assets/portrait.bin" to byteArrayOf(3, 4, 5))
        val byafManifest = """{"schemaVersion":"1","characters":["characters/main.json"],"scenarios":["scenarios/scene.json"]}""".toByteArray()
        val byaf = zip("manifest.json" to byafManifest, "characters/main.json" to json, "scenarios/scene.json" to "scene".toByteArray(), "payload.bin" to byteArrayOf(9, 8, 7))
        val png = pngWithCard(json)

        for ((fileName, bytes, format) in listOf(Triple("card.png", png, CardContainerFormat.PNG), Triple("card.charx", charx, CardContainerFormat.CHARX), Triple("card.byaf", byaf, CardContainerFormat.BYAF), Triple("card.json", json, CardContainerFormat.JSON))) {
            val repository = JvmCharacterRepository(RecoverableBlobStore(directory, clock), clock, ids)
            val imported = repository.importBytes(bytes, fileName) as DomainResult.Ok
            val id = imported.value.character.summary.id
            val before = imported.value.character.summary.revision
            val expected = JsonPrimitive("before")
            val path = listOf("data", "name")
            assertTrue(repository.patch(id, FieldPatch.of(before, listOf(FieldPatchOp.of(path, PatchExpected.Present.of(expected), PatchValue.Set.of(JsonPrimitive("after")))))) is DomainResult.Ok<*>)
            val reloaded = JvmCharacterRepository(RecoverableBlobStore(directory, clock), clock, ids)
            val exported = reloaded.exportBytes(id, format) as DomainResult.Ok
            val decoded = CardCodecFacade().decode(exported.value, fileName) as DomainResult.Ok
            assertEquals("after", decoded.value.rawJson.root.jsonObject["data"]!!.jsonObject["name"].toString().trim('"'))
            if (format == CardContainerFormat.CHARX) assertTrue(reloaded.exportBytes(id, CardContainerFormat.JSON) is DomainResult.Ok)
            when (format) {
                CardContainerFormat.CHARX -> assertArrayEquals(byteArrayOf(3, 4, 5), ZipSupport.read(exported.value).first { it.path == "assets/portrait.bin" }.bytes)
                CardContainerFormat.BYAF -> {
                    val entries = ZipSupport.read(exported.value).associateBy { it.path }
                    assertArrayEquals(byafManifest, entries.getValue("manifest.json").bytes)
                    assertArrayEquals("scene".toByteArray(), entries.getValue("scenarios/scene.json").bytes)
                    assertArrayEquals(byteArrayOf(9, 8, 7), entries.getValue("payload.bin").bytes)
                }
                CardContainerFormat.PNG -> assertTrue(exported.value.toString(Charsets.ISO_8859_1).contains("keep\u0000unrelated"))
                CardContainerFormat.JSON -> Unit
            }
        }
    }

    @Test fun `projects V2 and V3 data fields before and after disk reload`() = runBlocking {
        val cards = listOf(
            """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"V2 Name","creator":"V2 Creator","tags":["alpha","beta"],"description":"V2 Description","personality":"V2 Personality","scenario":"V2 Scenario","first_mes":"V2 First","alternate_greetings":["V2 Alt"],"mes_example":"","system_prompt":"V2 System","post_history_instructions":"V2 Post","creator_notes":"V2 Notes","character_book":null,"extensions":{"world":"V2 World"},"character_version":"1"}}""",
            """{"spec":"chara_card_v3","spec_version":"3.1","data":{"name":"V3 Name","creator":"V3 Creator","tags":["gamma"],"description":"V3 Description","personality":"V3 Personality","scenario":"V3 Scenario","first_mes":"V3 First","alternate_greetings":["V3 Alt"],"system_prompt":"V3 System","post_history_instructions":"V3 Post","creator_notes":"V3 Notes","character_book":{"name":"V3 Book"},"extensions":{"world":"V3 World"}}}""",
        )
        cards.forEachIndexed { index, json ->
            val directory = Files.createTempDirectory("character-projection-$index").toFile()
            val repository = JvmCharacterRepository(RecoverableBlobStore(directory, TestClock()), TestClock(), TestIds())
            val imported = repository.importBytes(json.toByteArray(), "projection-$index.json") as DomainResult.Ok
            val initial = imported.value.character
            assertEquals(if (index == 0) "V2 Name" else "V3 Name", initial.summary.name)
            assertEquals(if (index == 0) "V2 Creator" else "V3 Creator", initial.summary.creator)
            assertEquals(if (index == 0) listOf("alpha", "beta") else listOf("gamma"), initial.summary.tags)
            assertEquals(if (index == 0) "V2 Description" else "V3 Description", initial.description)
            assertEquals(if (index == 0) "V2 First" else "V3 First", initial.firstMessage)
            val revision = initial.summary.revision
            val expected = JsonPrimitive(initial.summary.name)
            val patched = repository.patch(initial.summary.id, FieldPatch.of(revision, listOf(FieldPatchOp.of(listOf("data", "name"), PatchExpected.Present.of(expected), PatchValue.Set.of(JsonPrimitive("Patched $index")))))) as DomainResult.Ok
            assertEquals("Patched $index", patched.value.summary.name)
            assertEquals(if (index == 0) "V2 First" else "V3 First", patched.value.firstMessage)
            val reloaded = JvmCharacterRepository(RecoverableBlobStore(directory, TestClock()), TestClock(), TestIds())
            val afterReload = reloaded.get(initial.summary.id) as DomainResult.Ok
            assertEquals("Patched $index", afterReload.value.summary.name)
            assertEquals(initial.description, afterReload.value.description)
            assertEquals(initial.firstMessage, afterReload.value.firstMessage)
            assertEquals(initial.summary.tags, afterReload.value.summary.tags)
        }
    }
    @Test fun `create stores V3 fields under data and projects them`() = runBlocking {
        val directory = Files.createTempDirectory("character-create-v3").toFile()
        try {
            val repository = JvmCharacterRepository(RecoverableBlobStore(directory, TestClock()), TestClock(), TestIds())
            val created = repository.create("Alice", mapOf("description" to JsonPrimitive("Description"))) as DomainResult.Ok
            assertEquals("Alice", created.value.summary.name)
            assertEquals("Description", created.value.description)
            assertEquals("chara_card_v3", created.value.rawDocument.root.jsonObject["spec"]!!.jsonPrimitive.content)
            assertEquals("Alice", created.value.rawDocument.root.jsonObject["data"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `explicit V2 spec controls hybrid V1 and V2 projection`() = runBlocking {
        val directory = Files.createTempDirectory("character-hybrid-v2").toFile()
        try {
            val hybrid = """{"name":"V1 Name","description":"v1","personality":"p1","scenario":"s1","first_mes":"f1","mes_example":"m1","spec":"chara_card_v2","spec_version":"2.0","data":{"name":"V2 Name","description":"v2","personality":"p2","scenario":"s2","first_mes":"f2","mes_example":"m2","creator_notes":"n","system_prompt":"sys","post_history_instructions":"post","alternate_greetings":[],"tags":[],"creator":"creator","character_version":"1","extensions":{}}}"""
            val repository = JvmCharacterRepository(RecoverableBlobStore(directory, TestClock()), TestClock(), TestIds())
            val imported = repository.importBytes(hybrid.toByteArray(), "hybrid.json") as DomainResult.Ok
            assertEquals("V2 Name", imported.value.character.summary.name)
            assertEquals("v2", imported.value.character.description)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `resolved CharX main asset propagates to avatar summary`() = runBlocking {
        val directory = Files.createTempDirectory("character-avatar").toFile()
        try {
            val codec = object : CharacterCardCodecPort {
                override fun decode(bytes: ByteArray, fileName: String) = DomainResult.Ok(
                    DecodedCharacterCard(
                        RawJsonDocument.fromJsonString("""{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Avatar"}}"""),
                        CardContainerFormat.CHARX,
                        CardSpecVersion.V3,
                        resolvedAssets = listOf(DecodedAsset("icon", "main", "png", "assets/main.png", 0)),
                        mainAssetPath = "assets/main.png",
                    ),
                )
                override fun encode(document: RawJsonDocument, format: CardContainerFormat) = DomainResult.Ok(document.root.toString().toByteArray())
            }
            val repository = JvmCharacterRepository(RecoverableBlobStore(directory, TestClock()), TestClock(), TestIds(), codec)
            val imported = repository.importBytes(byteArrayOf(1), "card.charx") as DomainResult.Ok
            assertTrue(imported.value.character.summary.hasAvatar)
        } finally { directory.deleteRecursively() }
    }

    private fun pngWithCard(card: ByteArray): ByteArray {
        val unknownType = "tEXt".toByteArray(Charsets.ISO_8859_1)
        val unknownData = "keep\u0000unrelated".toByteArray(Charsets.ISO_8859_1)
        val unknownCrc = java.util.zip.CRC32().apply { update(unknownType); update(unknownData) }.value.toInt()
        val unknown = java.nio.ByteBuffer.allocate(12 + unknownData.size).putInt(unknownData.size).put(unknownType).put(unknownData).putInt(unknownCrc).array()
        val type = "tEXt".toByteArray(Charsets.ISO_8859_1)
        val data = "chara\u0000${java.util.Base64.getEncoder().encodeToString(card)}".toByteArray(Charsets.ISO_8859_1)
        val crc = java.util.zip.CRC32().apply { update(type); update(data) }.value.toInt()
        val body = java.nio.ByteBuffer.allocate(12 + data.size).putInt(data.size).put(type).put(data).putInt(crc).array()
        val endType = "IEND".toByteArray(Charsets.ISO_8859_1)
        val endCrc = java.util.zip.CRC32().apply { update(endType) }.value.toInt()
        val end = java.nio.ByteBuffer.allocate(12).putInt(0).put(endType).putInt(endCrc).array()
        return byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + unknown + body + end
    }

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive -> files.forEach { (name, bytes) -> archive.putNextEntry(ZipEntry(name)); archive.write(bytes); archive.closeEntry() } }
        return output.toByteArray()
    }
}
