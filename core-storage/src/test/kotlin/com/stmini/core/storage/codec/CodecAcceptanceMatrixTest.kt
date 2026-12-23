package com.stmini.core.storage.codec

import com.stmini.core.model.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CodecAcceptanceMatrixTest {
    private val card = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"N","description":"d","personality":"p","scenario":"s","first_mes":"f","mes_example":"m","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"1","extensions":{"tavern_helper":{"enabled":true},"LittleWhiteBox":{"x":1},"regex_scripts":[1]}}}""".toByteArray()

    @Test fun pngCrcSignatureAndMetadataMatrix() {
        val first = chunk("tEXt", "chara\u0000${Base64.getEncoder().encodeToString("bad".toByteArray())}".toByteArray(Charsets.ISO_8859_1))
        val validChara = chunk("tEXt", "chara\u0000${Base64.getEncoder().encodeToString(card)}".toByteArray(Charsets.ISO_8859_1))
        val v3 = card.toString(Charsets.UTF_8).replace("chara_card_v2", "chara_card_v3").replace("2.0", "3.0").toByteArray()
        val ccv3 = chunk("tEXt", "ccv3\u0000${Base64.getEncoder().encodeToString(v3)}".toByteArray(Charsets.ISO_8859_1))
        val unknown = chunk("tEXt", "other\u0000keep".toByteArray(Charsets.ISO_8859_1))
        val png = png(first, validChara, ccv3, unknown)
        val decoded = PngCardCodec().decode(png, "x.png") as DomainResult.Ok
        assertEquals(CardSpecVersion.V3, decoded.value.specVersion)
        val out = PngCardCodec().encode(decoded.value) as DomainResult.Ok
        assertTrue(out.value.toString(Charsets.ISO_8859_1).contains("other\u0000keep"))
        val bad = png(validChara).copyOf().also { it[29] = (it[29].toInt() xor 1).toByte() }
        assertTrue(PngCardCodec().decode(bad, "x.png") is DomainResult.Ok)
        assertEquals("invalid_png_signature", (PngCardCodec().decode(byteArrayOf(1, 2), "x.png") as DomainResult.Err).error.code)
        assertTrue(PngCardCodec().decode(png(validChara) + byteArrayOf(9, 8, 7), "x.png") is DomainResult.Ok)
    }

    @Test fun `PNG falls back from corrupt ccv3 and ignores unrelated CRC and missing IEND`() {
        val good = """{"spec":"chara_card_v2","data":{"name":"Sparse"}}""".toByteArray()
        val badCcv3 = chunk("tEXt", "ccv3\u0000%%%".toByteArray(Charsets.ISO_8859_1))
        val chara = chunk("tEXt", "chara\u0000${Base64.getEncoder().encodeToString(good)}".toByteArray(Charsets.ISO_8859_1))
        val badIdat = chunk("IDAT", byteArrayOf(1, 2, 3)).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val raw = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + badIdat + badCcv3 + chara + byteArrayOf(7, 8, 9)
        val decoded = PngCardCodec().decode(raw, "sparse.png") as DomainResult.Ok
        assertEquals(CardSpecVersion.V2, decoded.value.specVersion)
    }

    @Test fun pngSupportsCompressedAndUncompressedITxt() {
        val encoded = Base64.getEncoder().encodeToString(card)
        val plain = "chara\u0000\u0000\u0000\u0000\u0000$encoded".toByteArray(Charsets.ISO_8859_1)
        val compressedBytes = ByteArrayOutputStream().also { DeflaterOutputStream(it).use { z -> z.write(encoded.toByteArray()) } }.toByteArray()
        val compressed = "ccv3\u0000\u0001\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + compressedBytes
        assertTrue(PngCardCodec().decode(png(chunk("iTXt", plain)), "x.png") is DomainResult.Ok)
        assertTrue(PngCardCodec().decode(png(chunk("iTXt", compressed)), "x.png") is DomainResult.Ok)
    }

    @Test fun pngV2ExportStripsStaleV3WithoutMutatingSpec() {
        val v2Chunk = chunk("tEXt", "chara\u0000${Base64.getEncoder().encodeToString(card)}".toByteArray(Charsets.ISO_8859_1))
        val stale = chunk("tEXt", "ccv3\u0000${Base64.getEncoder().encodeToString(card)}".toByteArray(Charsets.ISO_8859_1))
        val decoded = PngCardCodec().decode(png(v2Chunk, stale), "x.png") as DomainResult.Ok
        val output = (PngCardCodec().encode(decoded.value) as DomainResult.Ok).value
        val text = output.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("chara\u0000"))
        assertTrue(text.contains("ccv3\u0000"))
        assertEquals("chara_card_v2", decoded.value.rawJson.root.jsonObject["spec"]!!.toString().trim('"'))
        val redecoded = PngCardCodec().decode(output, "x.png") as DomainResult.Ok
        assertEquals(CardSpecVersion.V3, redecoded.value.specVersion)
    }

    @Test fun byafManifestFailuresAreValidationErrors() {
        val cases = listOf(
            "{}",
            "{\"schemaVersion\":\"1\"}",
            "{\"schemaVersion\":\"1\",\"characters\":[]}",
            "{\"schemaVersion\":\"1\",\"characters\":[\"missing.json\"]}",
            "{\"schemaVersion\":\"1\",\"characters\":[\"character.json\"]}"
        )
        for (manifest in cases) {
            val archive = zip("manifest.json" to manifest.toByteArray(), "character.json" to byteArrayOf('{'.code.toByte()))
            assertEquals("invalid_byaf_manifest", (ByafCardCodec().decode(archive, "x.byaf") as DomainResult.Err).error.code)
        }
    }
    @Test fun zipSecurityCentralDirectorySymlinkAndLimits() {
        val normal = zip("card.json" to card)
        val symlink = markSymlink(normal)
        assertTrue(CharxCardCodec().decode(symlink, "x.charx") is DomainResult.Ok)
        assertEquals("invalid_zip_security", (CharxCardCodec().decode(zip("../card.json" to card), "x.charx") as DomainResult.Err).error.code)
        assertEquals("invalid_zip_security", (CharxCardCodec().decode(zip("/etc/passwd" to card), "x.charx") as DomainResult.Err).error.code)
        assertTrue(CharxCardCodec().decode(zip("card.json" to card, "./card.json" to card), "x.charx") is DomainResult.Ok)
        val many = zip(*(0..8192).map { "x$it" to byteArrayOf(1) }.toTypedArray())
        assertEquals("invalid_zip_security", (CharxCardCodec().decode(many, "x.charx") as DomainResult.Err).error.code)
        val highlyCompressed = zip("card.json" to card + " ".repeat(2 * 1024 * 1024).toByteArray())
        assertTrue(CharxCardCodec().decode(highlyCompressed, "x.charx") is DomainResult.Ok)
    }

    @Test fun byafCollapsesLegalRelativeAssetPathsAndWarnsOnUnknownSchema() {
        val manifest = """{"schemaVersion":"2","characters":["characters/main.json"],"scenarios":[]}""".toByteArray()
        val character = """{"name":"N","images":[{"path":"../images/a.png","label":"main"}]}""".toByteArray()
        val archive = zip("manifest.json" to manifest, "characters/main.json" to character, "images/a.png" to byteArrayOf(1, 2))
        val decoded = ByafCardCodec().decode(archive, "x.byaf") as DomainResult.Ok
        assertEquals("images/a.png", decoded.value.resolvedAssets.single().zipPath)
        assertTrue(decoded.value.warnings.any { it.code == "unsupported_schema_version" })
    }

    @Test fun byafWarningsAndLosslessPatch() {
        val manifest = "{\"schemaVersion\":\"1\",\"characters\":[\"characters/main.json\"],\"scenarios\":[\"scenarios/missing.json\"]}".toByteArray()
        val archive = zip("manifest.json" to manifest, "characters/main.json" to card, "blob.bin" to byteArrayOf(7, 8, 9))
        val decoded = ByafCardCodec().decode(archive, "x.byaf") as DomainResult.Ok
        assertTrue(decoded.value.warnings.any { it.code == "missing_scenario" })
        val patched = RawJsonDocument.fromJsonString(card.toString(Charsets.UTF_8)).patchAt(listOf("data", "extensions", "tavern_helper", "enabled"), PatchValue.Set.of(JsonPrimitive(false))) as DomainResult.Ok
        val output = ByafCardCodec().encode(decoded.value.withDocument(patched.value)) as DomainResult.Ok
        val entries = ZipSupport.read(output.value)
        assertArrayEquals(byteArrayOf(7, 8, 9), entries.first { it.path == "blob.bin" }.bytes)
        assertArrayEquals(manifest, entries.first { it.path == "manifest.json" }.bytes)
    }

    @Test fun allCommunityCharacterCardsRoundTripAndPatch() {
        val names = listOf("tavern_helper_script_card.json")
        for (name in names) {
            val raw = Files.readAllBytes(Paths.get("D:/STmini/docs_archive/test_cards/$name"))
            val decoded = JsonCardCodec().decode(raw, name) as DomainResult.Ok
            val root = decoded.value.rawJson.root.jsonObject
            val patched = decoded.value.rawJson.patchAt(listOf("data", "name"), PatchValue.Set.of(JsonPrimitive("patched"))) as DomainResult.Ok
            val expectedName = root["data"]!!.jsonObject["name"]!!
            val patch = FieldPatch.of(0, listOf(FieldPatchOp.of(listOf("data", "name"), PatchExpected.Present.of(expectedName), PatchValue.Set.of(JsonPrimitive("patched")))))
            val revised = patch.applyTo(RevisionedDocument(0, decoded.value.rawJson), "card", name)
            assertTrue(decoded.value.rawJson.canonicalEquals(RawJsonDocument.fromJsonString(raw.toString(Charsets.UTF_8))))
            assertNotNull(patched.value.root.jsonObject["data"])
            assertNotNull(root["data"])
            assertTrue(revised is DomainResult.Ok)
            val pngCard = decoded.value.copy(originalContainer = png(chunk("tEXt", "chara\u0000${Base64.getEncoder().encodeToString(raw)}".toByteArray(Charsets.ISO_8859_1))))
            val pngOut = PngCardCodec().decode((PngCardCodec().encode(pngCard) as DomainResult.Ok).value, name) as DomainResult.Ok
            assertEquals(root.getValue("data").jsonObject.getValue("name"), pngOut.value.rawJson.root.jsonObject.getValue("data").jsonObject.getValue("name"))
            assertEquals(CardSpecVersion.V3, pngOut.value.specVersion)
            val charx = CharxCardCodec().decode(zip("card.json" to raw, "assets/unknown.bin" to byteArrayOf(4)), name) as DomainResult.Ok
            val charxOut = CharxCardCodec().encode(charx.value) as DomainResult.Ok
            val charxDecoded = CharxCardCodec().decode(charxOut.value, name) as DomainResult.Ok
            assertTrue(decoded.value.rawJson.canonicalEquals(charxDecoded.value.rawJson))
        }
        for (name in listOf("mvu_sample_card.json", "th_probe_card.json", "world_simulator_render_card.json")) {
            val raw = Files.readAllBytes(Paths.get("D:/STmini/docs_archive/test_cards/$name"))
            assertTrue(JsonCardCodec().decode(raw, name) is DomainResult.Ok, "$name is a community card with optional fields")
        }
        val worldbook = Files.readAllBytes(Paths.get("D:/STmini/docs_archive/test_cards/xiaobaix_chicago_world.json"))
        assertTrue(RawJsonDocument.fromJsonString(worldbook.toString(Charsets.UTF_8)).root.toString().contains("entries"))
    }

    private fun chunk(type: String, data: ByteArray): ByteArray { val t = type.toByteArray(Charsets.ISO_8859_1); val crc = java.util.zip.CRC32().apply { update(t); update(data) }.value.toInt(); return ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN).putInt(data.size).put(t).put(data).putInt(crc).array() }
    private fun png(vararg chunks: ByteArray): ByteArray = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + chunks.fold(byteArrayOf()) { a, b -> a + b } + chunk("IEND", byteArrayOf())
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray { val out = ByteArrayOutputStream(); ZipOutputStream(out).use { z -> files.forEach { (name, data) -> z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() } }; return out.toByteArray() }
    private fun markSymlink(input: ByteArray): ByteArray { val out = input.copyOf(); var p = 0; while (p <= out.size - 46) { if ((out[p].toInt() and 255) == 0x50 && (out[p + 1].toInt() and 255) == 0x4b && (out[p + 2].toInt() and 255) == 0x01 && (out[p + 3].toInt() and 255) == 0x02) { out[p + 38] = 0; out[p + 39] = 0; out[p + 40] = 0; out[p + 41] = 0xA0.toByte(); break }; p++ }; return out }
}
