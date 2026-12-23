package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class Phase5A1LosslessRepositoryTest {
    private class Clock : com.stmini.core.model.Clock { override fun nowEpochMs() = 1L }
    private class Ids : IdGenerator { private var next = 0; override fun nextId(prefix: String) = "$prefix-${++next}"; override fun nextToken(bytes: Int) = "token" }

    @Test fun `PNG preserves unknown chunk order across repository reload and refreshes ccv3 on edit`() = runBlocking {
        val directory = Files.createTempDirectory("phase5a-png")
        try {
            val cardJson = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"PNG card","description":"","personality":"","scenario":"","first_mes":"","mes_example":"","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":null,"creator":"","character_version":"1","extensions":{"vendor":{"keep":true}},"character_book":null}}"""
            val unknown = listOf(
                "gAMA" to byteArrayOf(0, 0, 3, 232.toByte()),
                "tEXt" to "vendor.one\u0000payload-one".toByteArray(Charsets.ISO_8859_1),
                "vpAg" to byteArrayOf(4, 0, 2, 9, 8),
                "iTXt" to "vendor.two\u00000\u0000\u0000\u0000payload-two".toByteArray(Charsets.ISO_8859_1),
            )
            val ccv3 = pngTextChunk("ccv3", java.util.Base64.getEncoder().encodeToString(cardJson.toByteArray(Charsets.UTF_8)))
            val original = pngContainer(listOf("IHDR" to byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0), ccv3) + unknown)
            val clock = Clock()
            val initialRepository = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            val id = (initialRepository.importBytes(original, "community.png") as DomainResult.Ok).value.character.summary.id
            val reloadedRepository = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            val unchanged = (reloadedRepository.exportBytes(id, CardContainerFormat.PNG) as DomainResult.Ok).value
            assertEquals(unknown.map { it.first to it.second.toList() }, extractExpectedUnknown(parsePngChunks(unchanged), unknown))
            val raw = (reloadedRepository.get(id) as DomainResult.Ok).value.rawDocument.root.jsonObject
            assertEquals(JsonNull, raw["data"]!!.jsonObject["tags"])
            assertEquals(JsonNull, raw["data"]!!.jsonObject["character_book"])

            val patched = reloadedRepository.patch(id, FieldPatch.of(0, listOf(FieldPatchOp.of(
                listOf("data", "name"), PatchExpected.Present.of(JsonPrimitive("PNG card")), PatchValue.Set.of(JsonPrimitive("PNG edited"))
            ))))
            assertTrue(patched is DomainResult.Ok)
            val edited = (reloadedRepository.exportBytes(id, CardContainerFormat.PNG) as DomainResult.Ok).value
            val chunks = parsePngChunks(edited)
            assertEquals(unknown.map { it.first to it.second.toList() }, extractExpectedUnknown(chunks, unknown))
            val metadata = chunks.filter { it.first == "tEXt" }.mapNotNull { (_, data) ->
                val zero = data.indexOf(0)
                if (zero > 0) data.copyOfRange(0, zero).toString(Charsets.ISO_8859_1) to data.copyOfRange(zero + 1, data.size).toString(Charsets.ISO_8859_1) else null
            }.toMap()
            val editedCard = java.util.Base64.getDecoder().decode(metadata.getValue("ccv3")).toString(Charsets.UTF_8)
            assertTrue(editedCard.contains("PNG edited"))
            assertTrue(editedCard.contains("\"tags\":null"))
            assertTrue(editedCard.contains("\"character_book\":null"))
        } finally { directory.toFile().deleteRecursively() }
    }

    private fun pngTextChunk(keyword: String, text: String): Pair<String, ByteArray> =
        "tEXt" to (keyword + "\u0000" + text).toByteArray(Charsets.ISO_8859_1)

    private fun pngContainer(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        output.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        (chunks + ("IEND" to byteArrayOf())).forEach { (type, data) ->
            val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
            output.write(java.nio.ByteBuffer.allocate(4).putInt(data.size).array())
            output.write(typeBytes)
            output.write(data)
            val crc = java.util.zip.CRC32().apply { update(typeBytes); update(data) }.value.toInt()
            output.write(java.nio.ByteBuffer.allocate(4).putInt(crc).array())
        }
        return output.toByteArray()
    }

    private fun extractExpectedUnknown(chunks: List<Pair<String, ByteArray>>, expected: List<Pair<String, ByteArray>>): List<Pair<String, List<Byte>>> =
        chunks.mapNotNull { chunk -> expected.firstOrNull { it.first == chunk.first && it.second.contentEquals(chunk.second) }?.let { it.first to it.second.toList() } }

    private fun parsePngChunks(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var offset = 8
        while (offset < bytes.size) {
            val length = java.nio.ByteBuffer.wrap(bytes, offset, 4).int
            val type = bytes.copyOfRange(offset + 4, offset + 8).toString(Charsets.ISO_8859_1)
            chunks += type to bytes.copyOfRange(offset + 8, offset + 8 + length)
            offset += length + 12
        }
        return chunks
    }

    @Test fun `programmatic CharX preserves assets and unknown ZIP entry through reload and name patch`() = runBlocking {
        val directory = Files.createTempDirectory("phase5a-charx")
        try {
            val card = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"CharX 🐈","description":"","personality":"","scenario":"","first_mes":"","mes_example":"","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"1","extensions":{},"character_book":{"entries":[{"keys":["forest"],"content":"Lore","extensions":{"keep":true}}]},"assets":[{"type":"icon","name":"main","ext":"png","uri":"embedded://assets/icon/main.png"}]}}""".toByteArray()
            val icon = byteArrayOf(1, 2, 3, 4)
            val opaque = "retain me".toByteArray()
            val archive = zip("card.json" to card, "assets/icon/main.png" to icon, "assets/other/meta.txt" to opaque)
            val clock = Clock()
            val first = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            val id = (first.importBytes(archive, "multi.charx") as DomainResult.Ok).value.character.summary.id
            val fresh = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            assertArrayEquals(archive, (fresh.exportBytes(id, CardContainerFormat.CHARX) as DomainResult.Ok).value)
            assertTrue(fresh.patch(id, namePatch("CharX 🐈", "CharX edited")).isOk())
            val exported = (fresh.exportBytes(id, CardContainerFormat.CHARX) as DomainResult.Ok).value
            val entries = com.stmini.core.storage.codec.ZipSupport.read(exported).associateBy { it.path }
            assertArrayEquals(icon, entries.getValue("assets/icon/main.png").bytes)
            assertArrayEquals(opaque, entries.getValue("assets/other/meta.txt").bytes)
            assertTrue(entries.getValue("card.json").bytes.toString(Charsets.UTF_8).contains("CharX edited"))
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test fun `programmatic native BYAF name edit keeps source lore scenario and extensions byte exact`() = runBlocking {
        val directory = Files.createTempDirectory("phase5a-byaf")
        try {
            val manifest = """{"schemaVersion":"1","characters":["characters/main.json"],"scenarios":["scenarios/one.json"]}""".toByteArray()
            val character = """{"name":"Native","displayName":"Native Display","persona":"persona {character}","isNSFW":false,"images":[],"loreItems":[{"key":"old, lore","value":"lore {user}","custom":{"keep":[1,2]}}],"nativeExtension":{"keep":true}}""".toByteArray()
            val scenario = """{"narrative":"native scene","firstMessages":[{"text":"hello"}],"formattingInstructions":"native format","sceneExtension":{"keep":"yes"}}""".toByteArray()
            val opaque = byteArrayOf(9, 8, 7)
            val archive = zip("manifest.json" to manifest, "characters/main.json" to character, "scenarios/one.json" to scenario, "assets/other/meta.txt" to opaque)
            val clock = Clock()
            val first = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            val id = (first.importBytes(archive, "native.byaf") as DomainResult.Ok).value.character.summary.id
            val fresh = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            assertArrayEquals(archive, (fresh.exportBytes(id, CardContainerFormat.BYAF) as DomainResult.Ok).value)
            assertTrue(fresh.patch(id, namePatch("Native", "Native edited")).isOk())
            val exported = (fresh.exportBytes(id, CardContainerFormat.BYAF) as DomainResult.Ok).value
            val entries = com.stmini.core.storage.codec.ZipSupport.read(exported).associateBy { it.path }
            assertArrayEquals(manifest, entries.getValue("manifest.json").bytes)
            assertArrayEquals(scenario, entries.getValue("scenarios/one.json").bytes)
            assertArrayEquals(opaque, entries.getValue("assets/other/meta.txt").bytes)
            val changedCharacter = RawJsonDocument.fromJsonString(entries.getValue("characters/main.json").bytes.toString(Charsets.UTF_8)).root.jsonObject
            assertEquals("Native edited", changedCharacter["name"]!!.jsonPrimitive.content)
            assertEquals(RawJsonDocument.fromJsonString(character.toString(Charsets.UTF_8)).root.jsonObject["loreItems"], changedCharacter["loreItems"])
            assertEquals(true, changedCharacter["nativeExtension"]!!.jsonObject["keep"]!!.jsonPrimitive.boolean)
        } finally { directory.toFile().deleteRecursively() }
    }

    private fun namePatch(old: String, new: String) = FieldPatch.of(0, listOf(FieldPatchOp.of(
        listOf("data", "name"), PatchExpected.Present.of(JsonPrimitive(old)), PatchValue.Set.of(JsonPrimitive(new))
    )))

    private fun DomainResult<CharacterDetail>.isOk() = this is DomainResult.Ok<*>

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { stream ->
            files.forEach { (path, bytes) -> stream.putNextEntry(java.util.zip.ZipEntry(path)); stream.write(bytes); stream.closeEntry() }
        }
        return output.toByteArray()
    }

    @Test fun `quirky BOM JSON survives repository recreation and only name patch changes`() = runBlocking {
        val directory = Files.createTempDirectory("phase5a-quirky")
        try {
            val clock = Clock()
            val raw = checkNotNull(javaClass.getResourceAsStream("/test_cards/legacy_quirky_v1_v2_card.json")).readBytes()
            val first = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            val imported = first.importBytes(raw, "legacy_quirky_v1_v2_card.json") as DomainResult.Ok
            assertEquals(emptyList<String>(), imported.value.character.summary.tags)
            val id = imported.value.character.summary.id
            val fresh = JvmCharacterRepository(RecoverableBlobStore(directory.toFile(), clock), clock, Ids())
            val unchanged = fresh.exportBytes(id, CardContainerFormat.JSON) as DomainResult.Ok
            assertArrayEquals(raw, unchanged.value)
            val parsedOriginal = unchanged.value.copyOfRange(3, unchanged.value.size).toString(Charsets.UTF_8).trimEnd()
            val originalData = RawJsonDocument.fromJsonString(parsedOriginal).root.jsonObject
            assertEquals(JsonNull, originalData["tags"])
            assertEquals(JsonNull, originalData["alternate_greetings"])
            assertEquals(JsonObject(emptyMap()), originalData["character_book"])
            assertTrue(parsedOriginal.contains("vendor.example"))

            val document = (fresh.get(id) as DomainResult.Ok).value.rawDocument
            val patched = fresh.patch(id, FieldPatch.of(0, listOf(FieldPatchOp.of(
                listOf("name"), PatchExpected.Present.of(JsonPrimitive("旧版·奇趣卡 🐈")), PatchValue.Set.of(JsonPrimitive("已改名 🐈"))
            ))))
            assertTrue(patched is DomainResult.Ok)
            val changed = fresh.exportBytes(id, CardContainerFormat.JSON) as DomainResult.Ok
            val changedText = changed.value.toString(Charsets.UTF_8)
            assertTrue(changedText.contains("已改名 🐈"))
            assertTrue(changedText.contains("\"tags\":null"))
            assertTrue(changedText.contains("\"alternate_greetings\":null"))
            assertTrue(changedText.contains("vendor.example"))
            assertEquals("旧版·奇趣卡 🐈", document.root.jsonObject["name"]!!.toString().trim('"'))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
