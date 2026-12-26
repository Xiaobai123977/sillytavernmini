package com.stmini.core.storage.codec

import com.stmini.core.model.ByteArraySource
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.DomainResult
import com.stmini.core.model.PatchValue
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.storage.media.JvmOfficeDocumentExtractor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch11Ccv3AndOfficeEdgeTest {
    private val pngSignature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)

    private data class TestChunk(val type: String, val data: ByteArray, val raw: ByteArray)

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array())
        out.write(typeBytes)
        out.write(data)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.toInt()).array())
        return out.toByteArray()
    }

    private fun parseRawChunks(bytes: ByteArray): List<TestChunk> {
        assertTrue(bytes.copyOfRange(0, 8).contentEquals(pngSignature))
        val out = ArrayList<TestChunk>()
        var pos = 8
        while (pos + 12 <= bytes.size) {
            val len = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.BIG_ENDIAN).int
            val type = String(bytes, pos + 4, 4, Charsets.ISO_8859_1)
            val data = bytes.copyOfRange(pos + 8, pos + 8 + len)
            val expectedCrc = ByteBuffer.wrap(bytes, pos + 8 + len, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
            val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
            val actualCrc = CRC32().apply { update(typeBytes); update(data) }.value
            assertEquals(expectedCrc, actualCrc, "CRC32 mismatch for $type")
            out += TestChunk(type, data, bytes.copyOfRange(pos, pos + len + 12))
            pos += len + 12
            if (type == "IEND") break
        }
        return out
    }

    private fun tEXt(keyword: String, value: String) =
        chunk("tEXt", keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + value.toByteArray(Charsets.ISO_8859_1))

    private fun baseCardJson(name: String = "原初角色"): String = """
        {
          "spec": "chara_card_v3",
          "spec_version": "3.0",
          "unknown_top": {"keep": [1, 2, {"a": true}]},
          "data": {
            "name": "$name",
            "description": "desc",
            "nickname": "小名",
            "creator_notes_multilingual": {"zh": "中文备注", "en": "English note"},
            "source": ["https://example.com/card"],
            "assets": [
              {"type": "icon", "name": "main", "uri": "__asset:assets/icon/main.png", "ext": "png", "custom_asset_key": 42}
            ],
            "group_only_greetings": ["群聊开场一"],
            "unknown_inner": {"nested": "untouched"}
          }
        }
    """.trimIndent()

    @Test
    fun `APNG and chara-ext-asset roundtrip preserves all animation and unknown chunks byte-for-byte`() {
        val rawJson = baseCardJson().toByteArray(Charsets.UTF_8)
        val acTL = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(2).putInt(0).array()
        val fcTL1 = ByteBuffer.allocate(26).order(ByteOrder.BIG_ENDIAN)
            .putInt(1).putInt(32).putInt(32).putInt(0).putInt(0).putShort(1).putShort(10).put(0).put(0).array()
        val fdAT1 = byteArrayOf(0, 0, 0, 1) + ByteArray(32) { 0x11 }
        val iDAT = ByteArray(48) { 0x33 }
        val fcTL2 = ByteBuffer.allocate(26).order(ByteOrder.BIG_ENDIAN)
            .putInt(2).putInt(32).putInt(32).putInt(0).putInt(0).putShort(1).putShort(10).put(0).put(0).array()
        val fdAT2 = byteArrayOf(0, 0, 0, 2) + ByteArray(32) { 0x22 }
        val extPayload = byteArrayOf(1, 2, 3, 4, 5, 0x7f, 0x00)
        val unknownPayload = byteArrayOf(9, 9, 8, 7, 6, 0, -1, -2)
        val iccp = ByteArray(64) { (it % 127).toByte() }
        val phys = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN).putInt(2835).putInt(2835).put(1).array()

        val png = ByteArrayOutputStream().apply {
            write(pngSignature)
            write(chunk("IHDR", ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).putInt(32).putInt(32).put(byteArrayOf(8, 6, 0, 0, 0)).array()))
            write(chunk("iCCP", "sRGB\u0000".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + iccp))
            write(chunk("acTL", acTL))
            write(chunk("fcTL", fcTL1))
            write(chunk("IDAT", iDAT))
            write(tEXt("ccv3", Base64.getEncoder().encodeToString(rawJson)))
            write(tEXt("chara", Base64.getEncoder().encodeToString(rawJson)))
            write(tEXt("chara-ext-asset_:icon_alt", Base64.getEncoder().encodeToString(extPayload)))
            write(chunk("fdAT", fdAT1))
            write(chunk("fcTL", fcTL2))
            write(chunk("fdAT", fdAT2))
            write(chunk("pHYs", phys))
            write(chunk("prVt", unknownPayload))
            write(chunk("zTXt", "Comment\u0000".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 120.toByte(), 156.toByte(), 3, 0, 0, 0, 0, 1)))
            write(chunk("IEND", byteArrayOf()))
        }.toByteArray()

        val codec = PngCardCodec()
        assertTrue(codec.isApng(png))
        assertTrue(isApng(png))
        assertFalse(isApng(pngSignature + chunk("IEND", byteArrayOf())))

        val decoded = codec.decode(png, "apng_card.png") as DomainResult.Ok
        assertEquals(CardSpecVersion.V3, decoded.value.specVersion)
        assertEquals("原初角色", decoded.value.rawJson.root.jsonObject.getValue("data").jsonObject.getValue("name").jsonPrimitive.content)

        val meta = Ccv3CardMetadataHelpers.readExtendedMetadata(decoded.value.rawJson)
        assertEquals("小名", meta.nickname)
        val patchedMeta = meta.copy(nickname = "新昵称", source = listOf("https://example.com/1", "https://example.com/2"))
        val patchedDoc = Ccv3CardMetadataHelpers.patchExtendedMetadata(decoded.value.rawJson, patchedMeta)
        val mutated = decoded.value.withDocument(patchedDoc)
        val encoded = codec.encode(mutated) as DomainResult.Ok

        val origChunks = parseRawChunks(png)
        val outChunks = parseRawChunks(encoded.value)
        val origTypes = origChunks.map { it.type }
        val outTypes = outChunks.map { it.type }
        assertTrue(outTypes.containsAll(listOf("acTL", "fcTL", "IDAT", "fdAT", "iCCP", "pHYs", "prVt", "zTXt", "IEND")))
        assertEquals(origTypes.filter { it in setOf("acTL", "fcTL", "fdAT") }, outTypes.filter { it in setOf("acTL", "fcTL", "fdAT") })

        // Every non-character-text original chunk must survive byte-for-byte (including CRC32).
        for (orig in origChunks.filter { it.type !in setOf("tEXt", "iTXt") }) {
            assertTrue(outChunks.any { it.raw.contentEquals(orig.raw) }, "Chunk ${orig.type} lost byte-exact fidelity")
        }
        // ext-asset chunks survived untouched too
        val preservedExt = codec.extractEmbeddedAsset(encoded.value, "icon_alt")
        assertArrayEquals(extPayload, preservedExt)

        // Re-decoding yields updated metadata and unknown fields intact
        val reDecoded = codec.decode(encoded.value, "apng_out.png") as DomainResult.Ok
        val reMeta = Ccv3CardMetadataHelpers.readExtendedMetadata(reDecoded.value.rawJson)
        assertEquals("新昵称", reMeta.nickname)
        assertEquals(listOf("https://example.com/1", "https://example.com/2"), reMeta.source)
        assertEquals("中文备注", reMeta.creatorNotesMultilingual["zh"])
        val dataObj = reDecoded.value.rawJson.root.jsonObject.getValue("data").jsonObject
        assertEquals("untouched", dataObj.getValue("unknown_inner").jsonObject.getValue("nested").jsonPrimitive.content)
        assertEquals(42, dataObj.getValue("assets").let { it as JsonArray }[0].jsonObject.getValue("custom_asset_key").jsonPrimitive.content.toInt())
        assertTrue(Ccv3CardMetadataHelpers.extractPngChunkTypes(encoded.value).contains("prVt"))
    }

    @Test
    fun `upsertPngExtAssets add replace and read roundtrip keeps APNG frames intact`() {
        val base = ByteArrayOutputStream().apply {
            write(pngSignature)
            write(chunk("IHDR", ByteArray(13)))
            write(chunk("acTL", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0)))
            write(chunk("fcTL", ByteArray(26)))
            write(chunk("IDAT", byteArrayOf(1, 2, 3)))
            write(chunk("fdAT", byteArrayOf(0, 0, 0, 1, 9, 8, 7)))
            write(tEXt("chara-ext-asset_:old_keep", Base64.getEncoder().encodeToString(byteArrayOf(7, 7))))
            write(tEXt("chara-ext-asset_:replace_me", Base64.getEncoder().encodeToString(byteArrayOf(0))))
            write(chunk("IEND", byteArrayOf()))
        }.toByteArray()

        val added = upsertPngExtAssets(base, mapOf("replace_me" to byteArrayOf(5, 6, 7), "extra/new" to byteArrayOf(10, 20, 30)))
        assertTrue(PngCardCodec.isApng(added))
        val assets = PngCardCodec().extractEmbeddedAssets(added)
        assertArrayEquals(byteArrayOf(5, 6, 7), assets["replace_me"])
        assertArrayEquals(byteArrayOf(10, 20, 30), assets["extra/new"])
        assertArrayEquals(byteArrayOf(7, 7), assets["old_keep"])

        val origChunks = parseRawChunks(base).filter { it.type != "tEXt" && it.type != "IEND" }
        val outChunks = parseRawChunks(added)
        for (o in origChunks) assertTrue(outChunks.any { it.raw.contentEquals(o.raw) })
        // last chunk must still be IEND
        assertEquals("IEND", outChunks.last().type)

        val replaced = codecUpsertAgain(added)
        assertArrayEquals(byteArrayOf(99), PngCardCodec().extractEmbeddedAsset(replaced, "extra/new"))
    }

    private fun codecUpsertAgain(png: ByteArray): ByteArray =
        PngCardCodec.upsertPngExtAssets(png, mapOf("extra/new" to byteArrayOf(99)))

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `CharX roundtrip preserves assets unknown entries and updated CCv3 metadata`() {
        val icon = byteArrayOf(137.toByte(), 80, 78, 71, 1, 2, 3, 4, 5)
        val customUnknown = byteArrayOf(0, 1, 255.toByte(), 13, 42, 99)
        val manifestExtra = "{\"vendor_extra\":true}".toByteArray()
        val archive = zipBytes(
            "card.json" to baseCardJson().toByteArray(),
            "assets/icon/main.png" to icon,
            "custom_unknown_dir/blob.bin" to customUnknown,
            "meta/extra.json" to manifestExtra,
        )
        val codec = CharxCardCodec()
        val decoded = (codec.decode(archive, "card.charx") as DomainResult.Ok).value
        // Unmodified export stays container-byte-identical
        assertArrayEquals(archive, (codec.encode(decoded) as DomainResult.Ok).value)

        val currentMeta = Ccv3CardMetadataHelpers.readExtendedMetadata(decoded.rawJson)
        val nextMeta = currentMeta.copy(
            nickname = "CharX 新昵称",
            creatorNotesMultilingual = mapOf("zh" to "改后中文", "ja" to "日本語メモ"),
            source = listOf("https://source.test/a", "tag:ccv3"),
            groupOnlyGreetings = listOf("群聊A", "群聊B"),
        )
        val nextDoc = Ccv3CardMetadataHelpers.patchExtendedMetadata(decoded.rawJson, nextMeta)
        val updated = decoded.withDocument(nextDoc)
        val encoded = codec.encode(updated) as DomainResult.Ok
        val entries = ZipSupport.read(encoded.value).associateBy { it.path }

        assertArrayEquals(icon, entries.getValue("assets/icon/main.png").bytes)
        assertArrayEquals(customUnknown, entries.getValue("custom_unknown_dir/blob.bin").bytes)
        assertArrayEquals(manifestExtra, entries.getValue("meta/extra.json").bytes)

        val reDecoded = codec.decode(encoded.value, "card2.charx") as DomainResult.Ok
        assertTrue(reDecoded.value.rawJson.canonicalEquals(nextDoc))
        val cardObj = JsonObjectCheck(reDecoded.value.rawJson.root.jsonObject)
        assertEquals(true, cardObj.root["unknown_top"] != null)
        assertEquals(42, (cardObj.data["assets"] as JsonArray)[0].jsonObject.getValue("custom_asset_key").jsonPrimitive.content.toInt())
    }

    private class JsonObjectCheck(val root: JsonObject) {
        val data: JsonObject = root.getValue("data").jsonObject
    }

    @Test
    fun `Ccv3CardMetadataHelpers patch and read are lossless including omission semantics`() {
        val raw = RawJsonDocument.fromJsonString(baseCardJson())
        val meta = Ccv3CardMetadataHelpers.readExtendedMetadata(raw)
        assertEquals("小名", meta.nickname)
        assertEquals(mapOf("zh" to "中文备注", "en" to "English note"), meta.creatorNotesMultilingual)
        assertEquals(listOf("https://example.com/card"), meta.source)
        assertEquals(1, meta.assets.size)
        assertEquals("icon", meta.assets[0].type)
        assertEquals(listOf("群聊开场一"), meta.groupOnlyGreetings)

        // Patch a roundtrip -> identical canonical document
        val roundtrip = Ccv3CardMetadataHelpers.patchExtendedMetadata(raw, meta)
        assertTrue(raw.canonicalEquals(roundtrip), "Metadata roundtrip should not mutate fields")

        // Clear everything -> target keys omitted, unknowns untouched
        val cleared = Ccv3CardMetadataHelpers.patchExtendedMetadata(raw, Ccv3ExtendedMetadata())
        val clearedRoot = cleared.root.jsonObject
        val clearedData = clearedRoot.getValue("data").jsonObject
        assertFalse(clearedData.containsKey("nickname"))
        assertFalse(clearedData.containsKey("creator_notes_multilingual"))
        assertFalse(clearedData.containsKey("source"))
        assertFalse(clearedData.containsKey("assets"))
        assertFalse(clearedData.containsKey("group_only_greetings"))
        assertEquals(raw.root.jsonObject["unknown_top"], clearedRoot["unknown_top"])
        assertEquals(raw.root.jsonObject.getValue("data").jsonObject["unknown_inner"], clearedData["unknown_inner"])
        assertEquals("原初角色", clearedData.getValue("name").jsonPrimitive.content)

        // Root fallback (V1 / flat JSON)
        val flat = RawJsonDocument.fromJsonString("""{"name":"N","ext_unknown":123}""")
        val flatPatched = Ccv3CardMetadataHelpers.patchExtendedMetadata(flat, meta.copy(nickname = "FlatNick"))
        assertEquals("FlatNick", flatPatched.root.jsonObject.getValue("nickname").jsonPrimitive.content)
        assertEquals(123, flatPatched.root.jsonObject.getValue("ext_unknown").jsonPrimitive.content.toInt())
        assertEquals("FlatNick", Ccv3CardMetadataHelpers.readExtendedMetadata(flatPatched).nickname)
    }

    private fun extractDoc(name: String, bytes: ByteArray, maxChars: Int = 50000) = runBlocking {
        JvmOfficeDocumentExtractor().extract(ByteArraySource.of(bytes), name, maxChars)
    }

    @Test
    fun `Office pptx speaker notes and xlsx shared inline number boolean formula and sheet names`() {
        val pptx = zipBytes(
            "ppt/slides/slide2.xml" to "<p:sld xmlns:p=\"p\" xmlns:a=\"a\"><p:sp><p:txBody><a:p><a:r><a:t>Second Slide</a:t></a:r></a:p></p:txBody></p:sp></p:sld>".toByteArray(),
            "ppt/slides/slide1.xml" to "<p:sld xmlns:p=\"p\" xmlns:a=\"a\"><p:sp><p:txBody><a:p><a:r><a:t>First Slide</a:t></a:r></a:p></p:txBody></p:sp></p:sld>".toByteArray(),
            "ppt/notesSlides/notesSlide1.xml" to "<p:notes xmlns:p=\"p\" xmlns:a=\"a\"><p:sp><p:txBody><a:p><a:r><a:t>Speaker note 1</a:t></a:r></a:p></p:txBody></p:sp></p:notes>".toByteArray(),
            "ppt/slides/_rels/slide1.xml.rels" to "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide\" Target=\"../notesSlides/notesSlide1.xml\"/></Relationships>".toByteArray(),
        )
        val pptxRes = extractDoc("deck.pptx", pptx)
        assertTrue(pptxRes is DomainResult.Ok, pptxRes.toString())
        val pptText = (pptxRes as DomainResult.Ok).value.text
        assertTrue(pptText.indexOf("First Slide") < pptText.indexOf("Second Slide"))
        assertTrue(pptText.contains("Speaker note 1"), pptText)

        val xlsx = zipBytes(
            "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Budget2026" sheetId="1" r:id="rId1"/><sheet name="NotesTab" sheetId="2" r:id="rId2"/></sheets></workbook>""".toByteArray(),
            "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""".toByteArray(),
            "xl/sharedStrings.xml" to """<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><si><t>Shared</t><r><t>Rich</t></r></si><si><t>Second</t></si></sst>""".toByteArray(),
            "xl/worksheets/sheet2.xml" to """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row><c t="s"><v>0</v></c><c t="inlineStr"><is><t>InlineVal</t></is></c><c><v>42.5</v></c><c t="b"><v>1</v></c><c><f>SUM(1,2)</f><v>3</v></c></row></sheetData></worksheet>""".toByteArray(),
            "xl/worksheets/sheet1.xml" to """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row><c t="s"><v>1</v></c></row></sheetData></worksheet>""".toByteArray(),
        )
        val xlsxRes = extractDoc("book.xlsx", xlsx)
        assertTrue(xlsxRes is DomainResult.Ok, xlsxRes.toString())
        val xText = (xlsxRes as DomainResult.Ok).value.text
        assertTrue(xText.contains("[Budget2026]"), xText)
        assertTrue(xText.contains("[NotesTab]"), xText)
        assertTrue(xText.contains("SharedRich | InlineVal | 42.5 | TRUE | 3"), xText)
        assertTrue(xText.contains("Second"), xText)
    }

    @Test
    fun `OpenDocument odt ods with repeated columns cap and odp are extracted`() {
        val contentXml = """
            <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0" xmlns:draw="urn:oasis:names:tc:opendocument:xmlns:drawing:1.0">
              <office:body>
                <office:text>
                  <text:h text:outline-level="1">Chapter Title</text:h>
                  <text:p>Hello<text:s text:c="3"/>World<text:tab/>Tabbed<text:line-break/>NextLine</text:p>
                </office:text>
                <office:presentation>
                  <draw:page draw:name="SlideOne"><draw:frame><draw:text-box><text:p>Slide 1 Body</text:p></draw:text-box></draw:frame></draw:page>
                  <draw:page draw:name="SlideTwo"><draw:frame><draw:text-box><text:p>Slide 2 Body</text:p><text:p>Second Para</text:p></draw:text-box></draw:frame></draw:page>
                </office:presentation>
                <table:table table:name="DataSheet">
                  <table:table-row>
                    <table:table-cell office:value-type="string"><text:p>A</text:p></table:table-cell>
                    <table:table-cell table:number-columns-repeated="999999999" office:value="7"><text:p>Rep</text:p></table:table-cell>
                  </table:table-row>
                </table:table>
              </office:body>
            </office:document-content>
        """.trimIndent()
        // Separate clean content per ODF type to verify each parser in isolation
        val odtXml = contentXml
        val odt = extractDoc("doc.odt", zipBytes("content.xml" to odtXml.toByteArray()))
        assertTrue(odt is DomainResult.Ok, odt.toString())
        val odtText = (odt as DomainResult.Ok).value.text
        assertTrue(odtText.contains("Chapter Title"), odtText)
        assertTrue(odtText.contains("Hello   World\tTabbed\nNextLine"), odtText)

        val ods = extractDoc("sheet.ods", zipBytes("content.xml" to contentXml.toByteArray()))
        assertTrue(ods is DomainResult.Ok, ods.toString())
        val odsText = (ods as DomainResult.Ok).value.text
        assertTrue(odsText.contains("[DataSheet]"), odsText)
        assertTrue(odsText.length < 20000, "Repeated columns must be bounded: ${odsText.length}")
        assertTrue(odsText.contains("7"), odsText)

        val odp = extractDoc("slides.odp", zipBytes("content.xml" to contentXml.toByteArray()))
        assertTrue(odp is DomainResult.Ok, odp.toString())
        val odpText = (odp as DomainResult.Ok).value.text
        assertTrue(odpText.contains("Slide 1 Body"), odpText)
        assertTrue(odpText.contains("Slide 2 Body\nSecond Para"), odpText)

        val docx = extractDoc("doc.docx", zipBytes("word/document.xml" to "<w:document xmlns:w=\"w\"><w:body><w:p><w:r><w:t>DocxAlpha</w:t></w:r></w:p><w:p><w:r><w:t>DocxBeta</w:t></w:r></w:p></w:body></w:document>".toByteArray()))
        assertTrue(docx is DomainResult.Ok)
        assertTrue((docx as DomainResult.Ok).value.text.contains("DocxAlpha\nDocxBeta"))
    }

    @Test
    fun `XXE and ZIP traversal and absolute entry paths are rejected`() {
        val xxeOdt = zipBytes("content.xml" to "<!DOCTYPE r [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><office:text xmlns:office=\"urn:o\"><p>&xxe;</p></office:text>".toByteArray())
        assertTrue(extractDoc("evil.odt", xxeOdt) is DomainResult.Err)

        val xxeOds = zipBytes("content.xml" to "<!DOCTYPE r [<!ENTITY xxe SYSTEM \"http://127.0.0.1/xxe\">]><table:table xmlns:table=\"urn:t\"><table:table-row><table:table-cell><p>&xxe;</p></table:table-cell></table:table-row></table:table>".toByteArray())
        assertTrue(extractDoc("evil.ods", xxeOds) is DomainResult.Err)

        val traversal = zipBytes(
            "../evil.xml" to "<x/>".toByteArray(),
            "ppt/slides/slide1.xml" to "<s><p><t>Slide</t></p></s>".toByteArray(),
        )
        assertTrue(extractDoc("evil.pptx", traversal) is DomainResult.Err)

        val absPath = zipBytes(
            "/abs/evil.xml" to "<x/>".toByteArray(),
            "ppt/slides/slide1.xml" to "<s><p><t>Slide</t></p></s>".toByteArray(),
        )
        assertTrue(extractDoc("evil.pptx", absPath) is DomainResult.Err)

        val drivePath = zipBytes("C:/evil.xml" to "<x/>".toByteArray(), "content.xml" to "<office:text xmlns:office=\"urn:o\"><text:p xmlns:text=\"urn:t\">hi</text:p></office:text>".toByteArray())
        assertTrue(extractDoc("evil.odt", drivePath) is DomainResult.Err)

        val encryptedOdt = zipBytes("META-INF/encryption.xml" to "<encryption/>".toByteArray(), "content.xml" to "<office:text/>".toByteArray())
        assertTrue(extractDoc("enc.odt", encryptedOdt) is DomainResult.Err)
    }
}
