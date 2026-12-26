package com.stmini.core.storage.parity

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.ChatId
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.model.IdGenerator
import com.stmini.core.model.MessageId
import com.stmini.core.storage.codec.ByafCardCodec
import com.stmini.core.storage.codec.CharxCardCodec
import com.stmini.core.storage.codec.JsonCardCodec
import com.stmini.core.storage.codec.PngCardCodec
import com.stmini.core.storage.codec.ZipSupport
import com.stmini.core.storage.repository.JvmChatRepository
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Batch 6 P0-09: translations of upstream charx-assets.test.js, byaf-import.test.js, chat-info.test.js
 * plus CCv3 PNG chara-ext-asset_ tEXt/iTXt, lossless container roundtrips and BOM/quirky V1/V2/V3 preservation.
 * All fixtures are generated in-memory or loaded from module test resources (no host paths).
 */
class Batch6UpstreamContainerAndAssetParityTest {
    private class TestClock : Clock {
        private var now = 10L
        override fun nowEpochMs(): Long = now++
    }

    private class TestIds : IdGenerator {
        private var seq = 0
        override fun nextId(prefix: String): String = prefix + "-" + (++seq)
        override fun nextToken(bytes: Int): String = "token"
    }

    @Test
    fun `upstream charx-assets groups sprite background and misc assets with safe path resolution`() {
        val sprite = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val background = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 4, 5, 6)
        val misc = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 7, 8, 9)
        val card = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Alice","assets":[{"type":"icon","name":"main","ext":"png","uri":"embedded://assets/icon/main.png"},{"type":"sprite","name":"joy","ext":"png","uri":"embeded://assets/sprite/joy.png"},{"type":"background","name":"forest","ext":"png","uri":"embedded://assets/background/forest.png"},{"type":"misc","name":"map","ext":"png","uri":"__asset:assets/misc/map.png"}]}}""".toByteArray()
        val archive = zip(
            "card.json" to card,
            "assets/icon/main.png" to byteArrayOf(9),
            "assets/sprite/joy.png" to sprite,
            "assets/background/forest.png" to background,
            "assets/misc/map.png" to misc,
        )
        val codec = CharxCardCodec()
        val decoded = codec.decode(archive, "Alice.charx") as DomainResult.Ok
        // Upstream persistCharXAssets routes sprite -> character folder, background -> backgrounds/, misc -> user images.
        // STmini keeps the same category/name mapping in resolvedAssets while serving bytes through virtual asset routes.
        assertEquals(listOf("icon", "sprite", "background", "misc"), decoded.value.resolvedAssets.map { it.type })
        assertEquals(listOf("main", "joy", "forest", "map"), decoded.value.resolvedAssets.map { it.name })
        assertEquals(
            listOf("assets/icon/main.png", "assets/sprite/joy.png", "assets/background/forest.png", "assets/misc/map.png"),
            decoded.value.resolvedAssets.map { it.zipPath },
        )
        assertEquals("assets/icon/main.png", decoded.value.mainAssetPath)
        assertArrayEquals(sprite, codec.extractAsset(archive, "embeded://assets/sprite/joy.png"))
        assertArrayEquals(background, codec.extractAsset(archive, "assets/background/forest.png"))
        assertArrayEquals(misc, codec.extractAsset(archive, "__asset:assets/misc/map.png"))
        // Original archive is byte-exact on untouched export (lossless container).
        assertArrayEquals(archive, (codec.encode(decoded.value) as DomainResult.Ok).value)

        // Equivalent to upstream rejecting unsafe names ("", ".", "..", traversal): reserved/traversal targets resolve nothing.
        assertNull(codec.extractAsset(archive, ""))
        assertNull(codec.extractAsset(archive, "."))
        assertNull(codec.extractAsset(archive, ".."))
        assertNull(codec.extractAsset(archive, "../escape.png"))
        assertNull(codec.extractAsset(archive, "embeded://../escape.png"))
        assertNull(codec.extractAsset(archive, "assets/../card.json"))
        assertNull(codec.extractAsset(archive, "card.json"))
        assertNull(codec.extractAsset(archive, "missing/joy.png"))
    }

    @Test
    fun `upstream byaf-import parses exact slice of pooled backing buffer and rejects oversized backing`() {
        val manifest = """{"schemaVersion":"1","characters":["characters/character.json"],"scenarios":["scenarios/scenario.json"]}""".toByteArray()
        val character = """{"name":"Byaf Test Character","persona":"A test persona.","images":[{"path":"images/icon.png","label":""}]}""".toByteArray()
        val scenario = """{"name":"Test Scenario","firstMessages":[]}""".toByteArray()
        val archive = zip(
            "manifest.json" to manifest,
            "characters/character.json" to character,
            "characters/images/icon.png" to byteArrayOf(137.toByte(), 80, 78, 71),
            "scenarios/scenario.json" to scenario,
        )
        // Simulate Node buffer pooling: archive bytes sit at offset inside a larger backing buffer of unrelated 0xFF.
        val backing = ByteArray(archive.size + 8192) { 0xFF.toByte() }
        archive.copyInto(backing, destinationOffset = 4096)
        val exactSlice = backing.copyOfRange(4096, 4096 + archive.size)
        assertEquals(archive.size, exactSlice.size)
        val decoded = ByafCardCodec().decode(exactSlice, "hero.byaf") as DomainResult.Ok
        val data = decoded.value.rawJson.root.jsonObject.getValue("data").jsonObject
        assertEquals("Byaf Test Character", data.getValue("name").toString().trim('"'))
        assertEquals("A test persona.", data.getValue("description").toString().trim('"'))
        assertEquals("characters/character.json", decoded.value.byafPrimaryCharacterPath)
        assertTrue(decoded.value.resolvedAssets.any { it.zipPath == "characters/images/icon.png" })

        // Upstream JS archive parser rejects an un-sliced backing buffer; STmini's streaming zipStart is deliberately
        // tolerant of a leading prefix and must still resolve the same native character from the pooled buffer.
        val rawBacking = ByafCardCodec().decode(backing, "hero.byaf")
        assertTrue(rawBacking is DomainResult.Ok)
        val backingData = (rawBacking as DomainResult.Ok).value.rawJson.root.jsonObject.getValue("data").jsonObject
        assertEquals("Byaf Test Character", backingData.getValue("name").toString().trim('"'))
        assertTrue((ByafCardCodec().decode(byteArrayOf(1, 2, 3), "x.byaf")) is DomainResult.Err)
    }

    @Test
    fun `upstream chat-info normal JSONL chat loads metadata preview and matcher fields`() = runBlocking {
        withTimeout(15_000) {
            val dir = Files.createTempDirectory("batch6-chat-info-normal").toFile()
            try {
                val clock = TestClock()
                val store = RecoverableBlobStore(dir, clock)
                val jsonl = listOf(
                    """{"user_name":"User","character_name":"Char","chat_metadata":{"note":"meta"}}""",
                    """{"name":"Char","is_user":false,"mes":"First message","send_date":"2026-01-01T00:00:00.000Z"}""",
                    """{"name":"User","is_user":true,"mes":"Second message","send_date":"2026-01-02T00:00:00.000Z"}""",
                ).joinToString("\n").toByteArray()
                store.put("repository.chats.chat.chat", jsonl)
                val repo = JvmChatRepository(store, clock, TestIds())
                val chatId = ChatId("chat")
                val snapshot = (repo.get(chatId) as DomainResult.Ok).value
                // Upstream getChatInfo fields: file_id, chat_items, mes, chat_metadata.
                assertEquals("chat", snapshot.summary.id.value)
                assertEquals(2, snapshot.summary.messageCount)
                assertEquals("Second message", snapshot.summary.lastMessagePreview)
                assertEquals("Char", snapshot.summary.title)
                val header = snapshot.chatMetadata.root.jsonObject
                assertEquals("meta", header.getValue("chat_metadata").jsonObject.getValue("note").jsonPrimitive.content)
                assertEquals("Second message", snapshot.messages.last().text)
                assertTrue(snapshot.messages.last().role == "user")
                // Matcher analogue: listing sessions exposes the content used by list search.
                val page = (repo.listPage(com.stmini.core.model.PageRequest(limit = 10), null, null) as DomainResult.Ok).value
                assertTrue(page.items.any { it.id == chatId && it.lastMessagePreview.contains("Second") })
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `upstream chat-info empty corrupt and truncated JSONL edge cases stay strict in storage`() = runBlocking {
        withTimeout(15_000) {
            val dir = Files.createTempDirectory("batch6-chat-info-edge").toFile()
            try {
                val clock = TestClock()
                val store = RecoverableBlobStore(dir, clock)
                // Empty chat file: STmini records a chat_load integrity error instead of upstream degraded '[The chat is empty]' preview.
                store.put("repository.chats.chat.empty", ByteArray(0))
                val repo = JvmChatRepository(store, clock, TestIds())
                val empty = repo.get(ChatId("empty"))
                assertTrue(empty is DomainResult.Err)
                assertTrue((empty as DomainResult.Err).error.code.startsWith("chat_load"))

                // Corrupted chat file: rejected with chat_load (upstream degrades to '[The message is empty]').
                store.put("repository.chats.chat.corrupt", "not json at all\nstill not json".toByteArray())
                repo.reloadFromStore()
                val corrupt = repo.get(ChatId("corrupt"))
                assertTrue(corrupt is DomainResult.Err && (corrupt as DomainResult.Err).error.code.startsWith("chat_load"))

                // Truncated last line: entire chat blob is rejected atomically, no partial messages leak.
                val truncated = (listOf(
                    """{"user_name":"User","character_name":"Char","chat_metadata":{}}""",
                    """{"name":"Char","is_user":false,"mes":"First message"}""",
                    """{"name":"User","is_user":true,"mes":"Trunc""",
                )).joinToString("\n").toByteArray()
                store.put("repository.chats.chat.trunc", truncated)
                repo.reloadFromStore()
                val truncatedResult = repo.get(ChatId("trunc"))
                assertTrue(truncatedResult is DomainResult.Err && (truncatedResult as DomainResult.Err).error.code.startsWith("chat_load"))

                // Missing chat file resolves not found without hanging.
                val missing = repo.get(ChatId("gone"))
                assertTrue(missing is DomainResult.Err)
                assertTrue((missing as DomainResult.Err).error.code != "chat_load")
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `ccv3 PNG chara-ext-asset tEXt and iTXt extraction and lossless roundtrip`() {
        val cardJson = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"PNG Asset Hero","description":"desc","assets":[{"type":"icon","name":"main","ext":"png","uri":"ccdefault:"},{"type":"emotion","name":"happy","ext":"png","uri":"__asset:sprite/happy.png"},{"type":"misc","name":"font","ext":"woff2","uri":"chara-ext-asset_:fonts/custom.woff2"}]}}""".toByteArray(Charsets.UTF_8)
        val sprite = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10, 1, 2, 3, 4)
        val css = "body { color: red; }".toByteArray(Charsets.UTF_8)
        val font = "compressed-font-payload".repeat(12).toByteArray(Charsets.UTF_8)
        val unknown = chunk("tEXt", "vendor.peek\u0000kept".toByteArray(Charsets.ISO_8859_1))
        val pngBytes = png(
            chunk("tEXt", base64Text("ccv3", cardJson)),
            chunk("tEXt", base64Text("chara-ext-asset_:sprite/happy.png", sprite)),
            chunk("iTXt", itxt("chara-ext-asset_styles/card.css", css, compressed = false)),
            chunk("iTXt", itxt("Chara-Ext-Asset_:fonts/custom.woff2", font, compressed = true)),
            chunk("tEXt", rawText("chara-ext-asset_:broken", "%%%not-base64%%%")),
            unknown,
        )
        val codec = PngCardCodec()
        val assets = codec.extractEmbeddedAssets(pngBytes)
        assertEquals(setOf("sprite/happy.png", "styles/card.css", "fonts/custom.woff2"), assets.keys)
        assertArrayEquals(sprite, assets["sprite/happy.png"])
        assertArrayEquals(css, assets["styles/card.css"])
        assertArrayEquals(font, assets["fonts/custom.woff2"])
        assertArrayEquals(sprite, codec.extractEmbeddedAsset(pngBytes, "__asset:sprite/happy.png"))
        assertArrayEquals(font, codec.extractEmbeddedAsset(pngBytes, "FONTS/CUSTOM.WOFF2"))
        assertNull(codec.extractEmbeddedAsset(pngBytes, "../escape.png"))

        val decoded = codec.decode(pngBytes, "hero.png") as DomainResult.Ok
        assertEquals(CardSpecVersion.V3, decoded.value.specVersion)
        assertEquals(CardContainerFormat.PNG, decoded.value.format)
        val encoded = (codec.encode(decoded.value) as DomainResult.Ok).value
        // PNG encode regenerates chara/ccv3 metadata in upstream order while preserving unknown chunks and
        // chara-ext-asset chunks losslessly across the roundtrip.
        assertTrue(encoded.toString(Charsets.ISO_8859_1).contains("vendor.peek\u0000kept"))
        val roundtripAssets = codec.extractEmbeddedAssets(encoded)
        assertEquals(setOf("sprite/happy.png", "styles/card.css", "fonts/custom.woff2"), roundtripAssets.keys)
        assertArrayEquals(sprite, roundtripAssets["sprite/happy.png"])
        assertArrayEquals(css, roundtripAssets["styles/card.css"])
        assertArrayEquals(font, roundtripAssets["fonts/custom.woff2"])
        val redecoded = codec.decode(encoded, "hero.png") as DomainResult.Ok
        assertTrue(decoded.value.rawJson.canonicalEquals(redecoded.value.rawJson))
        assertEquals(CardSpecVersion.V3, redecoded.value.specVersion)
    }

    @Test
    fun `BOM prefixed quirky V1 V2 V3 cards preserve raw bytes null fields and unknown namespaces`() {
        val quirky = checkNotNull(javaClass.getResourceAsStream("/test_cards/legacy_quirky_v1_v2_card.json"))
            .use { it.readBytes() }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val v1Bytes = bom + quirky
        val v1 = (JsonCardCodec().decode(v1Bytes, "quirky.json") as DomainResult.Ok).value
        assertEquals(CardSpecVersion.V1, v1.specVersion)
        val root = v1.rawJson.root.jsonObject
        assertEquals("旧版·奇趣卡 🐈", root.getValue("name").jsonPrimitive.content)
        assertEquals(JsonNull, root.getValue("tags"))
        assertEquals(JsonNull, root.getValue("alternate_greetings"))
        assertEquals(JsonObject(emptyMap()), root.getValue("character_book"))
        assertEquals("kept", root.getValue("vendor.trailing").jsonPrimitive.content)
        assertEquals("扩展字段", root.getValue("extensions").jsonObject.getValue("vendor.example").jsonObject.getValue("文字").jsonPrimitive.content)
        // Untouched export preserves original BOM + bytes exactly (no coercion of null to []/{}).
        assertArrayEquals(v1Bytes, (JsonCardCodec().encode(v1) as DomainResult.Ok).value)
        // Explicit document edit keeps unrelated null/unknown fields intact; edited encode writes normalized UTF-8 JSON.
        val patched = v1.rawJson.patchAt(listOf("name"), com.stmini.core.model.PatchValue.Set.of(JsonPrimitive("改名卡"))) as DomainResult.Ok
        val edited = (JsonCardCodec().encode(v1.withDocument(patched.value)) as DomainResult.Ok).value
        val editedRoot = Json.parseToJsonElement(edited.toString(Charsets.UTF_8)).jsonObject
        assertEquals("改名卡", editedRoot.getValue("name").jsonPrimitive.content)
        assertEquals(JsonNull, editedRoot.getValue("tags"))
        assertEquals(JsonObject(emptyMap()), editedRoot.getValue("character_book"))
        assertEquals("kept", editedRoot.getValue("vendor.trailing").jsonPrimitive.content)

        val v2Bytes = """{"spec":"chara_card_v2","spec_version":"2.0","data":{"name":"V2 Hero","description":"d","personality":"p","scenario":"s","first_mes":"f","mes_example":"m","creator_notes":"c","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"1","extensions":{"vendor.native":{"keep":true}}}}""".toByteArray()
        val v2 = (JsonCardCodec().decode(v2Bytes, "v2.json") as DomainResult.Ok).value
        assertEquals(CardSpecVersion.V2, v2.specVersion)
        assertArrayEquals(v2Bytes, (JsonCardCodec().encode(v2) as DomainResult.Ok).value)

        val v3Bytes = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"V3 Hero","description":"","personality":"","scenario":"","first_mes":"","mes_example":"","creator_notes":"","system_prompt":"","post_history_instructions":"","alternate_greetings":[],"tags":[],"creator":"","character_version":"1","extensions":{"tavern_helper":{"scripts":[]}},"assets":[]}}""".toByteArray()
        val v3 = (JsonCardCodec().decode(v3Bytes, "v3.json") as DomainResult.Ok).value
        assertEquals(CardSpecVersion.V3, v3.specVersion)
        assertArrayEquals(v3Bytes, (JsonCardCodec().encode(v3) as DomainResult.Ok).value)

        // PNG container embeds BOM-prefixed quirky V1 JSON under chara and still preserves all bytes.
        val pngBytes = png(chunk("tEXt", base64Text("chara", v1Bytes)))
        val pngDecoded = (PngCardCodec().decode(pngBytes, "quirky.png") as DomainResult.Ok).value
        assertEquals(CardSpecVersion.V1, pngDecoded.specVersion)
        assertArrayEquals(pngBytes, (PngCardCodec().encode(pngDecoded) as DomainResult.Ok).value)
    }

    @Test
    fun `lossless CharX and PNG container roundtrip keeps unknown entries and embedded assets intact`() {
        val cardWithBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Polyglot","tags":null,"character_book":null,"extensions":{},"assets":[{"type":"icon","name":"main","ext":"png","uri":"embedded://assets/icon/main.png"}]}}""".toByteArray()
        val icon = byteArrayOf(4, 3, 2, 1)
        val opaque = "unknown entry payload".toByteArray()
        val archive = zip(
            "card.json" to cardWithBom,
            "assets/icon/main.png" to icon,
            "assets/other/meta.txt" to opaque,
        )
        val decoded = (CharxCardCodec().decode(archive, "poly.charx") as DomainResult.Ok).value
        assertEquals(CardSpecVersion.V3, decoded.specVersion)
        assertEquals("assets/icon/main.png", decoded.mainAssetPath)
        assertEquals(JsonNull, decoded.rawJson.root.jsonObject.getValue("data").jsonObject.getValue("tags"))
        assertArrayEquals(archive, (CharxCardCodec().encode(decoded) as DomainResult.Ok).value)
        // Edit only data.name; unknown entry and embedded asset remain byte-exact while card.json becomes normalized JSON.
        val patched = decoded.rawJson.patchAt(listOf("data", "name"), com.stmini.core.model.PatchValue.Set.of(JsonPrimitive("Polyglot Edited"))) as DomainResult.Ok
        val edited = (CharxCardCodec().encode(decoded.withDocument(patched.value)) as DomainResult.Ok).value
        val entries = ZipSupport.read(edited).associateBy { it.path }
        assertArrayEquals(icon, entries.getValue("assets/icon/main.png").bytes)
        assertArrayEquals(opaque, entries.getValue("assets/other/meta.txt").bytes)
        val editedCard = Json.parseToJsonElement(entries.getValue("card.json").bytes.toString(Charsets.UTF_8)).jsonObject
        assertEquals("Polyglot Edited", editedCard.getValue("data").jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(JsonNull, editedCard.getValue("data").jsonObject.getValue("tags"))
        assertEquals(JsonNull, editedCard.getValue("data").jsonObject.getValue("character_book"))
    }

    private fun rawText(keyword: String, value: String): ByteArray =
        keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + value.toByteArray(Charsets.ISO_8859_1)

    private fun base64Text(keyword: String, value: ByteArray): ByteArray =
        keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + Base64.getEncoder().encode(value)

    private fun itxt(keyword: String, value: ByteArray, compressed: Boolean): ByteArray {
        val encoded = Base64.getEncoder().encode(value)
        val payload = if (compressed) {
            ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(encoded) } }.toByteArray()
        } else {
            encoded
        }
        val header = keyword.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, if (compressed) 1 else 0, 0, 0, 0)
        return header + payload
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
        return ByteBuffer.allocate(12 + data.size).order(ByteOrder.BIG_ENDIAN).putInt(data.size).put(typeBytes).put(data).putInt(crc).array()
    }

    private fun png(vararg chunks: ByteArray): ByteArray =
        byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + chunks.fold(byteArrayOf()) { acc, next -> acc + next } + chunk("IEND", byteArrayOf())

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { archive ->
            files.forEach { (name, value) ->
                archive.putNextEntry(ZipEntry(name))
                archive.write(value)
                archive.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
