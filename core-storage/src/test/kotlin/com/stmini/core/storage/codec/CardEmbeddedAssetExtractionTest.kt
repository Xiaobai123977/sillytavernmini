package com.stmini.core.storage.codec

import com.stmini.core.model.DomainResult
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CardEmbeddedAssetExtractionTest {

    private val sampleV3Json = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Alice","assets":[{"type":"icon","name":"main","ext":"png","uri":"ccdefault:"},{"type":"emotion","name":"happy","ext":"png","uri":"__asset:0"}]}}"""
        .toByteArray(Charsets.UTF_8)

    @Test
    fun `PNG extracts tEXt and iTXt chara-ext-asset chunks with or without colon and skips malformed chunks`() {
        val asset0 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val assetBg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 9, 8)
        val assetPlainItxt = "body { color: red; }".toByteArray(Charsets.UTF_8)
        val assetCompressedItxt = "compressed-font-payload-".repeat(20).toByteArray(Charsets.UTF_8)

        // Unpadded base64 with whitespace to verify tolerant decoding
        val unpaddedB64 = Base64.getEncoder().withoutPadding().encodeToString(asset0).chunked(4).joinToString("\n ")
        val pngBytes = png(
            chunk("tEXt", textRaw("ccv3", Base64.getEncoder().encodeToString(sampleV3Json))),
            chunk("tEXt", textRaw("chara-ext-asset_:0", unpaddedB64)),
            chunk("tEXt", textBase64("chara-ext-asset_assets/bg.jpg", assetBg)),
            chunk("iTXt", itxtBase64("chara-ext-asset_:styles/card.css", assetPlainItxt, compressed = false)),
            chunk("iTXt", itxtBase64("Chara-Ext-Asset_:fonts/custom.woff2", assetCompressedItxt, compressed = true)),
            // Malformed chunks that must be gracefully skipped
            chunk("tEXt", textRaw("chara-ext-asset_:broken", "%%%not-base64%%%")),
            chunk("tEXt", textBase64("chara-ext-asset_:../escape.png", byteArrayOf(7, 7, 7))),
            chunk("iTXt", "chara-ext-asset_:badzlib\u0000\u0001\u0000\u0000\u0000not-zlib".toByteArray(Charsets.ISO_8859_1)),
            chunk("tEXt", textRaw("unrelated", "ignored")),
        )

        val codec = PngCardCodec()
        val extracted = codec.extractEmbeddedAssets(pngBytes)

        assertEquals(setOf("0", "assets/bg.jpg", "styles/card.css", "fonts/custom.woff2"), extracted.keys)
        assertArrayEquals(asset0, extracted["0"])
        assertArrayEquals(assetBg, extracted["assets/bg.jpg"])
        assertArrayEquals(assetPlainItxt, extracted["styles/card.css"])
        assertArrayEquals(assetCompressedItxt, extracted["fonts/custom.woff2"])

        // Single-key extraction supports prefixes and case-insensitive lookup
        assertArrayEquals(asset0, codec.extractEmbeddedAsset(pngBytes, "__asset:0"))
        assertArrayEquals(asset0, codec.extractEmbeddedAsset(pngBytes, "chara-ext-asset_:0"))
        assertArrayEquals(assetBg, codec.extractEmbeddedAsset(pngBytes, "ASSETS/BG.JPG"))
        assertNull(codec.extractEmbeddedAsset(pngBytes, "../escape.png"))
        assertNull(codec.extractEmbeddedAsset(pngBytes, "missing"))
    }

    @Test
    fun `PNG enforces per-asset and total embedded byte limits and handles non-PNG safely`() {
        val small = ByteArray(16) { it.toByte() }
        val big = ByteArray(256) { 0x5A }
        val pngBytes = png(
            chunk("tEXt", textBase64("chara-ext-asset_:small", small)),
            chunk("tEXt", textBase64("chara-ext-asset_:big", big)),
        )

        val codec = PngCardCodec()
        val limited = codec.extractEmbeddedAssets(pngBytes, maxAssetBytes = 64, maxTotalBytes = 128)
        assertEquals(setOf("small"), limited.keys)
        assertArrayEquals(small, limited["small"])
        assertNull(codec.extractEmbeddedAsset(pngBytes, "big", maxAssetBytes = 64))

        assertTrue(codec.extractEmbeddedAssets("not-a-png".toByteArray()).isEmpty())
        assertNull(codec.extractEmbeddedAsset("not-a-png".toByteArray(), "small"))
    }

    @Test
    fun `PNG lossless decode and encode round-trip preserves chara-ext-asset chunks intact`() {
        val spriteBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 42, 43)
        val originalPng = png(
            chunk("tEXt", textBase64("ccv3", sampleV3Json)),
            chunk("tEXt", textBase64("chara-ext-asset_:0", spriteBytes)),
            chunk("iTXt", itxtBase64("chara-ext-asset_:theme.css", ".x{color:#fff}".toByteArray(), compressed = true)),
        )

        val codec = PngCardCodec()
        val decoded = codec.decode(originalPng, "alice.png") as DomainResult.Ok
        val reencoded = codec.encode(decoded.value) as DomainResult.Ok

        val redecoded = codec.decode(reencoded.value, "alice.png") as DomainResult.Ok
        assertTrue(decoded.value.rawJson.canonicalEquals(redecoded.value.rawJson))

        val assetsAfterRoundTrip = codec.extractEmbeddedAssets(reencoded.value)
        assertArrayEquals(spriteBytes, assetsAfterRoundTrip["0"])
        assertArrayEquals(".x{color:#fff}".toByteArray(), assetsAfterRoundTrip["theme.css"])
    }

    @Test
    fun `CharX extracts assets with scheme and slash variants lists paths and blocks traversal`() {
        val iconBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2)
        val audioBytes = "ID3-audio-bytes".toByteArray()
        val fontBytes = "wOF2-font-bytes".toByteArray()
        val cssBytes = ".card { font-size: 14px; }".toByteArray()

        val archive = zip(
            "card.json" to sampleV3Json,
            "assets/icon/main.png" to iconBytes,
            "assets/audio/bgm.mp3" to audioBytes,
            "assets/fonts/display.woff2" to fontBytes,
            "assets/styles/theme.css" to cssBytes,
        )

        val codec = CharxCardCodec()
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "assets/icon/main.png"))
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "embeded://assets/icon/main.png"))
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "embedded://assets/icon/main.png"))
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "EMBEDED:///assets/icon/main.png"))
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "/assets/icon/main.png"))
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "icon/main.png"))
        assertArrayEquals(iconBytes, codec.extractAsset(archive, "ASSETS/ICON/MAIN.PNG"))
        assertArrayEquals(audioBytes, codec.extractAsset(archive, "__asset:assets/audio/bgm.mp3"))
        assertArrayEquals(fontBytes, codec.extractAsset(archive, "assets\\fonts\\display.woff2"))
        assertArrayEquals(cssBytes, codec.extractAsset(archive, "styles/theme.css"))

        // Traversal and reserved metadata files must be blocked
        assertNull(codec.extractAsset(archive, "../card.json"))
        assertNull(codec.extractAsset(archive, "assets/../card.json"))
        assertNull(codec.extractAsset(archive, "embeded://../card.json"))
        assertNull(codec.extractAsset(archive, "assets/icon/../../card.json"))
        assertNull(codec.extractAsset(archive, "card.json"))
        assertNull(codec.extractAsset(archive, "C:/windows/win.ini"))
        assertNull(codec.extractAsset(archive, "assets/missing.png"))

        // Size cap enforcement
        assertNull(codec.extractAsset(archive, "assets/audio/bgm.mp3", maxBytes = 4))

        // Asset listing excludes card.json
        val paths = codec.listAssetPaths(archive)
        assertEquals(
            listOf(
                "assets/icon/main.png",
                "assets/audio/bgm.mp3",
                "assets/fonts/display.woff2",
                "assets/styles/theme.css",
            ),
            paths,
        )

        // Prefixed polyglot (PNG + ZIP) container works identically
        val polyglot = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + archive
        assertArrayEquals(iconBytes, codec.extractAsset(polyglot, "embeded://assets/icon/main.png"))
        assertEquals(paths, codec.listAssetPaths(polyglot))

        // Original CharX decode/encode round-trip remains lossless
        val decoded = codec.decode(archive, "alice.charx") as DomainResult.Ok
        val encoded = codec.encode(decoded.value) as DomainResult.Ok
        assertNotNull(codec.extractAsset(encoded.value, "assets/audio/bgm.mp3"))
    }

    private fun textRaw(keyword: String, value: String): ByteArray =
        "$keyword\u0000$value".toByteArray(Charsets.ISO_8859_1)

    private fun textBase64(keyword: String, value: ByteArray): ByteArray =
        textRaw(keyword, Base64.getEncoder().encodeToString(value))

    private fun itxtBase64(keyword: String, value: ByteArray, compressed: Boolean): ByteArray {
        val encoded = Base64.getEncoder().encode(value)
        val payload = if (compressed) {
            ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(encoded) } }.toByteArray()
        } else {
            encoded
        }
        return "$keyword\u0000${if (compressed) '\u0001' else '\u0000'}\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + payload
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
        return ByteBuffer.allocate(12 + data.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(data.size)
            .put(typeBytes)
            .put(data)
            .putInt(crc)
            .array()
    }

    private fun png(vararg chunks: ByteArray): ByteArray =
        byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) +
            chunks.fold(byteArrayOf()) { acc, next -> acc + next } +
            chunk("IEND", byteArrayOf())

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
