package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.codec.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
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
        val json = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"before","description":"d","personality":"p","scenario":"s","first_mes":"f","mes_example":"m"}}""".toByteArray()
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
