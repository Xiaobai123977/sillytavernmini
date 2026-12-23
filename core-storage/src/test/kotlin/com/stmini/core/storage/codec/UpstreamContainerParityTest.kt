package com.stmini.core.storage.codec

import com.stmini.core.model.DomainResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UpstreamContainerParityTest {
    @Test fun `BYAF converts Backyard character and scenario fixtures with macros lore and assets`() {
        val manifest = """{"schemaVersion":"1","characters":["characters/hero.json"],"scenarios":["scenarios/one.json","scenarios/two.json","scenarios/broken.json"]}""".toByteArray()
        val character = """{"name":"Hero","displayName":"Hero Display","persona":"#{user}: meets {character}","isNSFW":true,"loreItems":[{"key":"magic, castle","value":"#{character} guards {user}"}],"images":[{"path":"assets/hero.png","label":"main"}]}""".toByteArray()
        val first = """{"narrative":"A {character} story","firstMessages":[{"text":"#{character}: Hello {user}"}],"exampleMessages":[{"text":"{user}: Hi"},{"text":"{character}: Welcome"}],"formattingInstructions":"Use {character}","backgroundImage":"assets/bg.png"}""".toByteArray()
        val second = """{"firstMessages":[{"text":"#{character}: Alternate {user}"}]}""".toByteArray()
        val archive = zip(
            "manifest.json" to manifest,
            "characters/hero.json" to character,
            "scenarios/one.json" to first,
            "scenarios/two.json" to second,
            "scenarios/broken.json" to "{".toByteArray(),
            "characters/assets/hero.png" to byteArrayOf(1, 2),
            "assets/bg.png" to byteArrayOf(3, 4),
        )

        val result = ByafCardCodec().decode(archive, "hero.byaf") as DomainResult.Ok
        val data = result.value.rawJson.root.jsonObject.getValue("data").jsonObject
        assertEquals("Hero", data.getValue("name").toString().trim('"'))
        assertEquals("{{user}}: meets {{char}}", data.getValue("description").toString().trim('"'))
        assertEquals("{{char}}: Hello {{user}}", data.getValue("first_mes").toString().trim('"'))
        assertEquals("{{char}}: Alternate {{user}}", data.getValue("alternate_greetings").jsonArray.first().toString().trim('"'))
        assertTrue(data.getValue("mes_example").toString().contains("<START>"))
        assertEquals("nsfw", data.getValue("tags").jsonArray.first().toString().trim('"'))
        assertEquals(1, data.getValue("character_book").jsonObject.getValue("entries").jsonArray.size)
        assertEquals("characters/assets/hero.png", result.value.mainAssetPath)
        assertTrue(result.value.warnings.any { it.code == "corrupt_scenario" })

        val patchedDocument = result.value.rawJson.patchAt(listOf("data", "name"), com.stmini.core.model.PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive("Patched Hero"))) as DomainResult.Ok
        val exported = ByafCardCodec().encode(result.value.withDocument(patchedDocument.value)) as DomainResult.Ok
        val entries = ZipSupport.read(exported.value).associateBy { it.path }
        val exportedCharacter = Json.parseToJsonElement(entries.getValue("characters/hero.json").bytes.toString(Charsets.UTF_8)).jsonObject
        assertEquals("Patched Hero", exportedCharacter.getValue("name").toString().trim('"'))
        val exportedScenario = Json.parseToJsonElement(entries.getValue("scenarios/one.json").bytes.toString(Charsets.UTF_8)).jsonObject
        assertTrue(exportedScenario.getValue("narrative").toString().contains("story"))
        assertArrayEquals(second, entries.getValue("scenarios/two.json").bytes)
        assertArrayEquals(byteArrayOf(3, 4), entries.getValue("assets/bg.png").bytes)
    }

    @Test fun `CharX resolves all upstream embedded URI spellings and chooses main icon`() {
        val card = """{"spec":"chara_card_v3","spec_version":"3.1","data":{"assets":[{"type":"icon","name":"other","ext":"png","uri":"embeded://assets/other.png"},{"type":"icon","name":"main","ext":"png","uri":"embedded://assets/main.png"},{"type":"sprite","name":"joy","ext":"webp","uri":"__asset:assets/joy.webp"}]}}""".toByteArray()
        val archive = zip("card.json" to card, "assets/other.png" to byteArrayOf(1), "assets/main.png" to byteArrayOf(2), "assets/joy.webp" to byteArrayOf(3))
        val decoded = CharxCardCodec().decode(archive, "hero.charx") as DomainResult.Ok
        assertEquals("assets/main.png", decoded.value.mainAssetPath)
        assertEquals(listOf("assets/other.png", "assets/main.png", "assets/joy.webp"), decoded.value.resolvedAssets.map { it.zipPath })
        assertEquals("sprite", decoded.value.resolvedAssets[2].type)
    }

    @Test fun `CharX accepts redundant leading slashes on embedded URI`() {
        val card = """{"spec":"chara_card_v3","data":{"assets":[{"type":"icon","name":"main","uri":"embedded:///assets/a.png"}]}}""".toByteArray()
        val decoded = CharxCardCodec().decode(zip("card.json" to card, "assets/a.png" to byteArrayOf(9)), "a.charx") as DomainResult.Ok
        assertEquals("assets/a.png", decoded.value.mainAssetPath)
    }

    @Test fun `CharX trims embedded URI and leaves missing main icon unresolved`() {
        val card = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"assets":[{"type":"icon","name":"other","ext":"png","uri":" embeded://assets/other.png "},{"type":"icon","name":"main","ext":"png","uri":"embedded://assets/missing.png"}]}}""".toByteArray()
        val decoded = CharxCardCodec().decode(zip("card.json" to card, "assets/other.png" to byteArrayOf(1)), "hero.charx") as DomainResult.Ok
        assertEquals(listOf("assets/other.png"), decoded.value.resolvedAssets.map { it.zipPath })
        assertNull(decoded.value.mainAssetPath)
        assertTrue(decoded.value.warnings.any { it.code == "missing_asset" })
    }

    @Test fun `CharX warns and skips asset URI traversal`() {
        val card = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"assets":[{"type":"icon","uri":"embedded://../outside.png"}]}}""".toByteArray()
        val result = CharxCardCodec().decode(zip("card.json" to card), "hero.charx") as DomainResult.Ok
        assertTrue(result.value.warnings.any { it.code == "unresolved_asset" })
    }

    @Test fun `PNG skips oversized iTXt metadata without allocating unbounded output`() {
        val expanded = ByteArray(17 * 1024 * 1024) { 0x41 }
        val compressed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(expanded) } }.toByteArray()
        val itxt = "ccv3\u0000\u0001\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + compressed
        val result = PngCardCodec().decode(png(chunk("iTXt", itxt)), "bomb.png") as DomainResult.Err
        assertEquals("missing_character_metadata", result.error.code)
    }

    @Test fun `BYAF accepts upstream manifest without schema version and patches selected valid scenario`() {
        val manifest = """{"characters":["characters/character.json"],"scenarios":["scenarios/bad.json","scenarios/good.json"]}""".toByteArray()
        val character = """{"name":"Hero","persona":"A persona","loreItems":[{"key":"magic","value":"old","custom":{"keep":true}}]}""".toByteArray()
        val archive = zip(
            "manifest.json" to manifest,
            "characters/character.json" to character,
            "scenarios/bad.json" to "{".toByteArray(),
            "scenarios/good.json" to "{\"narrative\":\"old scenario\"}".toByteArray(),
        )
        val decoded = ByafCardCodec().decode(archive, "hero.byaf") as DomainResult.Ok
        val updated = decoded.value.rawJson.patchAt(listOf("data", "scenario"), com.stmini.core.model.PatchValue.Set.of(kotlinx.serialization.json.JsonPrimitive("new scenario"))) as DomainResult.Ok
        val output = ByafCardCodec().encode(decoded.value.withDocument(updated.value)) as DomainResult.Ok
        val entries = ZipSupport.read(output.value).associateBy { it.path }
        val scenario = Json.parseToJsonElement(entries.getValue("scenarios/good.json").bytes.toString(Charsets.UTF_8)).jsonObject
        assertEquals("new scenario", scenario.getValue("narrative").toString().trim('"'))
        assertArrayEquals("{".toByteArray(), entries.getValue("scenarios/bad.json").bytes)
        val lore = Json.parseToJsonElement(entries.getValue("characters/character.json").bytes.toString(Charsets.UTF_8)).jsonObject
            .getValue("loreItems").jsonArray.single().jsonObject
        assertEquals("true", lore.getValue("custom").jsonObject.getValue("keep").toString())
    }

    @Test fun `PNG V2 export writes upstream chara and converted ccv3 metadata`() {
        val v2 = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"Hero","description":"","personality":"","scenario":"","first_mes":"","mes_example":"","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"","extensions":{}}}""".toByteArray()
        val decoded = PngCardCodec().decode(png(chunk("tEXt", text("chara", v2))), "card.png") as DomainResult.Ok
        val encoded = PngCardCodec().encode(decoded.value) as DomainResult.Ok
        val metadata = encoded.value // decoded again to verify selected V3 conversion
        val result = PngCardCodec().decode(metadata, "card.png") as DomainResult.Ok
        assertEquals(com.stmini.core.model.CardSpecVersion.V3, result.value.specVersion)
        assertEquals("Hero", result.value.rawJson.root.jsonObject.getValue("data").jsonObject.getValue("name").toString().trim('"'))
    }

    @Test fun `PNG duplicate metadata keeps ccv3 precedence`() {
        val v2 = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"First","description":"","personality":"","scenario":"","first_mes":"","mes_example":"","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"","extensions":{}}}""".toByteArray()
        val v2Later = v2.toString(Charsets.UTF_8).replace("First", "Later").toByteArray()
        val v3 = """{"spec":"chara_card_v3","spec_version":"3.0","data":{}}""".toByteArray()
        val invalid = "chara\u0000%%%".toByteArray(Charsets.ISO_8859_1)
        val png = png(
            chunk("tEXt", invalid),
            chunk("tEXt", text("chara", v2)),
            chunk("iTXt", itxt("chara", v2Later, compressed = false)),
            chunk("tEXt", text("ccv3", v3)),
        )
        val decoded = PngCardCodec().decode(png, "card.png") as DomainResult.Ok
        assertEquals(com.stmini.core.model.CardSpecVersion.V3, decoded.value.specVersion)
        assertEquals("{}", decoded.value.rawJson.root.jsonObject.getValue("data").toString())
    }

    @Test fun `PNG skips an invalid first matching chunk when a later duplicate is valid`() {
        val valid = """{"spec":"chara_card_v3","spec_version":"3.0","data":{}}""".toByteArray()
        val png = png(
            chunk("tEXt", text("chara", "not-json".toByteArray())),
            chunk("tEXt", text("chara", valid)),
        )
        val result = PngCardCodec().decode(png, "card.png")
        assertEquals("{}", ((result as DomainResult.Ok).value.rawJson.root as kotlinx.serialization.json.JsonObject)["data"].toString())
    }

    private fun text(keyword: String, value: ByteArray): ByteArray = "$keyword\u0000${Base64.getEncoder().encodeToString(value)}".toByteArray(Charsets.ISO_8859_1)
    private fun itxt(keyword: String, value: ByteArray, compressed: Boolean): ByteArray {
        val payload = if (compressed) ByteArrayOutputStream().also { DeflaterOutputStream(it).use { out -> out.write(Base64.getEncoder().encode(value)) } }.toByteArray() else Base64.getEncoder().encode(value)
        return "$keyword\u0000${if (compressed) '\u0001' else '\u0000'}\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + payload
    }
    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc = java.util.zip.CRC32().apply { update(typeBytes); update(data) }.value.toInt()
        return ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN).putInt(data.size).put(typeBytes).put(data).putInt(crc).array()
    }
    private fun png(vararg chunks: ByteArray): ByteArray = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + chunks.fold(byteArrayOf()) { a, b -> a + b } + chunk("IEND", byteArrayOf())
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { archive -> files.forEach { (name, value) -> archive.putNextEntry(ZipEntry(name)); archive.write(value); archive.closeEntry() } }
        return out.toByteArray()
    }
}
