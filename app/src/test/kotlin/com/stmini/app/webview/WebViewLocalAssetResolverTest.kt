package com.stmini.app.webview

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CardSpecVersion
import com.stmini.core.model.CharacterId
import com.stmini.core.model.CharacterSummary
import com.stmini.core.model.PersonaId
import com.stmini.core.model.PersonaSummary
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.storage.repository.CharacterContainerSnapshot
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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WebViewLocalAssetResolverTest {

    private val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
    private val jpegMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16)
    private val webpMagic = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
    private val gifMagic = "GIF89a\u0001\u0000".toByteArray(Charsets.ISO_8859_1)

    @Test
    fun `route parser decodes UTF-8 paths preserves plus signs and blocks traversal`() {
        assertEquals(
            LocalAssetRoute.ActiveCardAsset("emotion/happy.webp"),
            WebViewLocalAssetRoutes.parseRoute("/assets/emotion/happy.webp?v=2#top"),
        )
        assertEquals(
            LocalAssetRoute.CharacterCardAsset(CharacterId("char-1"), "bg/castle.png"),
            WebViewLocalAssetRoutes.parseRoute("/card-assets/char-1/bg/castle.png"),
        )
        assertEquals(
            LocalAssetRoute.LegacyCharacterAvatar("爱莉丝.png"),
            WebViewLocalAssetRoutes.parseRoute("/characters/%E7%88%B1%E8%8E%89%E4%B8%9D.png?v=123"),
        )
        assertEquals(
            LocalAssetRoute.LegacyUserAvatar("Alice+Bob.png"),
            WebViewLocalAssetRoutes.parseRoute("/User%20Avatars/Alice+Bob.png"),
        )
        assertEquals(
            LocalAssetRoute.MediaBlob("att-42"),
            WebViewLocalAssetRoutes.parseRoute("/media/att-42"),
        )

        // All directory traversal / null-byte / malformed percent variants must be rejected
        val rejected = listOf(
            "/assets/../secret.txt",
            "/assets/%2e%2e/secret.txt",
            "/assets/sub/..%2f..%2fetc/passwd",
            "/assets/sub/..\\..\\secret.txt",
            "/card-assets/../char-1/a.png",
            "/characters/../secret.png",
            "/User%20Avatars/../secret.png",
            "/media/..%2Ffoo",
            "/assets/foo%00.png",
            "/assets/%ZZbad.png",
            "/assets/C:/windows/win.ini",
        )
        for (path in rejected) {
            assertNull(WebViewLocalAssetRoutes.parseRoute(path), "Expected traversal/invalid path to be rejected: $path")
        }
    }

    @Test
    fun `MIME inference covers extensions and magic byte sniffing`() {
        val extExpectations = mapOf(
            "a.png" to "image/png",
            "a.jpg" to "image/jpeg",
            "a.jpeg" to "image/jpeg",
            "a.webp" to "image/webp",
            "a.gif" to "image/gif",
            "a.avif" to "image/avif",
            "a.svg" to "image/svg+xml",
            "a.ico" to "image/x-icon",
            "a.bmp" to "image/bmp",
            "a.mp3" to "audio/mpeg",
            "a.ogg" to "audio/ogg",
            "a.wav" to "audio/wav",
            "a.m4a" to "audio/mp4",
            "a.flac" to "audio/flac",
            "a.mp4" to "video/mp4",
            "a.webm" to "video/webm",
            "a.woff2" to "font/woff2",
            "a.woff" to "font/woff",
            "a.ttf" to "font/ttf",
            "a.otf" to "font/otf",
            "a.css" to "text/css",
            "a.js" to "application/javascript",
            "a.mjs" to "application/javascript",
            "a.json" to "application/json",
            "a.html" to "text/html",
            "a.txt" to "text/plain",
        )
        for ((name, expected) in extExpectations) {
            assertEquals(expected, WebViewAssetMimeTypes.infer(name), "Extension mismatch for $name")
        }

        // Magic byte sniffing for extensionless assets
        assertEquals("image/png", WebViewAssetMimeTypes.infer("/avatar/char", pngMagic))
        assertEquals("image/jpeg", WebViewAssetMimeTypes.infer("/avatar/char", jpegMagic))
        assertEquals("image/webp", WebViewAssetMimeTypes.infer("/avatar/char", webpMagic))
        assertEquals("image/gif", WebViewAssetMimeTypes.infer("/avatar/char", gifMagic))
        assertEquals("image/svg+xml", WebViewAssetMimeTypes.infer("/media/icon", "<svg xmlns='http://www.w3.org/2000/svg'></svg>".toByteArray()))
        assertEquals("audio/ogg", WebViewAssetMimeTypes.infer("/media/sfx", "OggS\u0000\u0002".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("font/woff2", WebViewAssetMimeTypes.infer("/media/f", "wOF2\u0000\u0001".toByteArray(Charsets.ISO_8859_1)))

        // Avatar sniffing overrides mismatched legacy .png extension when real bytes are WebP
        assertEquals("image/webp", WebViewAssetMimeTypes.infer("Alice.png", webpMagic, preferSniffForImages = true))
    }

    @Test
    fun `resolver resolves CharX PNG CCv3 assets character and persona avatars and media blobs`() {
        val charxId = CharacterId("char-charx")
        val pngId = CharacterId("char-png")
        val personaId = PersonaId("persona-hero")
        val personaDocId = PersonaId("persona-doc")

        val charxCardJson = """
            {
              "spec": "chara_card_v3",
              "spec_version": "3.0",
              "data": {
                "name": "Alice",
                "assets": [
                  { "type": "icon", "name": "main", "ext": "png", "uri": "ccdefault:" },
                  { "type": "emotion", "name": "happy", "ext": "webp", "uri": "embeded://assets/emotion/images/happy.webp" },
                  { "type": "user_icon", "name": "card_user", "ext": "png", "uri": "embeded://assets/user_icon/card_user.png" },
                  { "type": "other", "name": "badge", "ext": "png", "uri": "data:image/png;base64,${Base64.getEncoder().encodeToString(pngMagic)}" }
                ]
              }
            }
        """.trimIndent()
        val cssBytes = ".panel { color: #111; }".toByteArray()
        val charxBytes = zip(
            "card.json" to charxCardJson.toByteArray(Charsets.UTF_8),
            "assets/emotion/images/happy.webp" to webpMagic,
            "assets/user_icon/card_user.png" to pngMagic,
            "assets/styles/card.css" to cssBytes,
        )

        val pngCardJson = """
            {
              "spec": "chara_card_v3",
              "spec_version": "3.0",
              "data": {
                "name": "Bob",
                "assets": [
                  { "type": "background", "name": "tavern", "ext": "jpg", "uri": "__asset:0" }
                ]
              }
            }
        """.trimIndent()
        val pngCardBytes = png(
            chunk("tEXt", "ccv3\u0000${Base64.getEncoder().encodeToString(pngCardJson.toByteArray())}".toByteArray(Charsets.ISO_8859_1)),
            chunk("tEXt", "chara-ext-asset_:0\u0000${Base64.getEncoder().encodeToString(jpegMagic)}".toByteArray(Charsets.ISO_8859_1)),
            chunk("tEXt", "chara-ext-asset_direct.gif\u0000${Base64.getEncoder().encodeToString(gifMagic)}".toByteArray(Charsets.ISO_8859_1)),
        )

        val charxSnapshot = CharacterContainerSnapshot(
            id = charxId,
            name = "Alice",
            revision = 1L,
            updatedAtEpochMs = 100L,
            containerFormat = CardContainerFormat.CHARX,
            document = RawJsonDocument.fromJsonString(charxCardJson),
            originalContainer = charxBytes,
            mainAssetPath = "assets/icon/main.png",
            hasCustomAvatar = false,
        )
        val pngSnapshot = CharacterContainerSnapshot(
            id = pngId,
            name = "Bob",
            revision = 1L,
            updatedAtEpochMs = 200L,
            containerFormat = CardContainerFormat.PNG,
            document = RawJsonDocument.fromJsonString(pngCardJson),
            originalContainer = pngCardBytes,
            mainAssetPath = null,
            hasCustomAvatar = false,
        )

        val snapshots = mutableMapOf(charxId to charxSnapshot, pngId to pngSnapshot)
        val charAvatars = mapOf(charxId to webpMagic, pngId to pngMagic)
        val characters = listOf(
            CharacterSummary.of(charxId, "Alice", "c", emptyList(), CardContainerFormat.CHARX, CardSpecVersion.V3, false, true, 1L, 100L),
            CharacterSummary.of(pngId, "Bob", "c", emptyList(), CardContainerFormat.PNG, CardSpecVersion.V3, false, true, 1L, 200L),
        )
        val personas = listOf(
            PersonaSummary(personaId, "Hero", isDefault = true, revision = 1L, updatedAtEpochMs = 10L),
            PersonaSummary(personaDocId, "Traveler", isDefault = false, revision = 1L, updatedAtEpochMs = 20L),
        )
        val personaDocs = mapOf(
            personaDocId to RawJsonDocument.fromJsonString("""{"name":"Traveler","avatarMediaId":"media-traveler"}"""),
        )
        val personaAvatars = mapOf(personaId to gifMagic)
        val mediaBlobs = mapOf(
            "media-traveler" to jpegMagic,
            "att-99" to pngMagic,
        )

        var snapshotFetchCount = 0
        val resolver = DefaultWebViewLocalAssetResolver(
            characterSnapshotProvider = { id ->
                snapshotFetchCount++
                snapshots[id]
            },
            characterAvatarProvider = { id -> charAvatars[id] },
            charactersProvider = { characters },
            personasProvider = { personas },
            personaDocumentProvider = { id -> personaDocs[id] },
            personaAvatarProvider = { id -> personaAvatars[id] },
            mediaBlobProvider = { id -> mediaBlobs[id] },
        )
        resolver.updateActiveContext(characterId = charxId, personaId = personaId)

        // 1. CharX /assets/* via CCv3 name, URI path, ccdefault:, inline data URL, and direct ZIP path
        val happyByName = resolver.resolve("/assets/happy")
        assertNotNull(happyByName)
        assertArrayEquals(webpMagic, happyByName!!.bytes)
        assertEquals("image/webp", happyByName.mimeType)

        val happyByPath = resolver.resolve("/assets/emotion/images/happy.webp")
        assertNotNull(happyByPath)
        assertArrayEquals(webpMagic, happyByPath!!.bytes)

        val mainCcDefault = resolver.resolve("/assets/main.png")
        assertNotNull(mainCcDefault)
        assertArrayEquals(webpMagic, mainCcDefault!!.bytes)
        assertEquals("image/webp", mainCcDefault.mimeType)

        val badgeDataUrl = resolver.resolve("/assets/badge.png")
        assertNotNull(badgeDataUrl)
        assertArrayEquals(pngMagic, badgeDataUrl!!.bytes)
        assertEquals("image/png", badgeDataUrl.mimeType)

        val directCss = resolver.resolve("/assets/styles/card.css")
        assertNotNull(directCss)
        assertArrayEquals(cssBytes, directCss!!.bytes)
        assertEquals("text/css", directCss.mimeType)

        // 2. /card-assets/<otherCharacterId>/* resolves PNG chara-ext-asset_ even while CharX card is active
        val pngByCcv3Name = resolver.resolve("/card-assets/${pngId.value}/tavern.jpg")
        assertNotNull(pngByCcv3Name)
        assertArrayEquals(jpegMagic, pngByCcv3Name!!.bytes)
        assertEquals("image/jpeg", pngByCcv3Name.mimeType)

        val pngDirectChunk = resolver.resolve("/card-assets/${pngId.value}/direct.gif")
        assertNotNull(pngDirectChunk)
        assertArrayEquals(gifMagic, pngDirectChunk!!.bytes)
        assertEquals("image/gif", pngDirectChunk.mimeType)

        // 3. Character avatars: /avatar/char, /avatar/char/<id>, /characters/<name>.png?v=1
        val activeCharAvatar = resolver.resolve("/avatar/char")
        assertNotNull(activeCharAvatar)
        assertArrayEquals(webpMagic, activeCharAvatar!!.bytes)
        assertEquals("image/webp", activeCharAvatar.mimeType)

        val bobAvatar = resolver.resolve("/avatar/char/${pngId.value}")
        assertNotNull(bobAvatar)
        assertArrayEquals(pngMagic, bobAvatar!!.bytes)
        assertEquals("image/png", bobAvatar.mimeType)

        val legacyAliceAvatar = resolver.resolve("/characters/Alice.png?v=42")
        assertNotNull(legacyAliceAvatar)
        assertArrayEquals(webpMagic, legacyAliceAvatar!!.bytes)
        assertEquals("image/webp", legacyAliceAvatar.mimeType)

        // 4. Persona avatars: /avatar/user, /avatar/user/<id>, /User%20Avatars/<name>.png, CCv3 user_icon fallback
        val activeUserAvatar = resolver.resolve("/avatar/user")
        assertNotNull(activeUserAvatar)
        assertArrayEquals(gifMagic, activeUserAvatar!!.bytes)
        assertEquals("image/gif", activeUserAvatar.mimeType)

        val travelerAvatar = resolver.resolve("/avatar/user/${personaDocId.value}")
        assertNotNull(travelerAvatar)
        assertArrayEquals(jpegMagic, travelerAvatar!!.bytes)
        assertEquals("image/jpeg", travelerAvatar.mimeType)

        val legacyUserAvatar = resolver.resolve("/User%20Avatars/Hero.png")
        assertNotNull(legacyUserAvatar)
        assertArrayEquals(gifMagic, legacyUserAvatar!!.bytes)

        val ccv3UserIcon = resolver.resolve("/User%20Avatars/card_user.png")
        assertNotNull(ccv3UserIcon)
        assertArrayEquals(pngMagic, ccv3UserIcon!!.bytes)

        // 5. Media blobs: /media/<id> and /media/<id>.png
        val mediaExact = resolver.resolve("/media/att-99")
        assertNotNull(mediaExact)
        assertArrayEquals(pngMagic, mediaExact!!.bytes)
        assertEquals("image/png", mediaExact.mimeType)

        val mediaWithExt = resolver.resolve("/media/att-99.png")
        assertNotNull(mediaWithExt)
        assertArrayEquals(pngMagic, mediaWithExt!!.bytes)

        // 6. Active context switch changes /assets/* and /avatar/char immediately
        resolver.updateActiveContext(characterId = pngId, personaId = personaDocId)
        val switchedAsset = resolver.resolve("/assets/tavern")
        assertNotNull(switchedAsset)
        assertArrayEquals(jpegMagic, switchedAsset!!.bytes)
        assertArrayEquals(pngMagic, resolver.resolve("/avatar/char")!!.bytes)
        assertArrayEquals(jpegMagic, resolver.resolve("/avatar/user")!!.bytes)

        // 7. Cache clears cleanly
        resolver.clearCache()
        assertNotNull(resolver.resolve("/assets/tavern"))
        assertTrue(snapshotFetchCount > 0)
    }

    @Test
    fun `WebViewRequestInterceptor routes local assets returns 404 on miss or traversal and never intercepts external URLs`() {
        val resolver = object : WebViewLocalAssetResolver {
            override fun resolve(rawPath: String): LocalAssetPayload? = when (WebViewLocalAssetRoutes.parseRoute(rawPath)) {
                LocalAssetRoute.ActiveCardAsset("bg.png") -> LocalAssetPayload(pngMagic, "image/png")
                LocalAssetRoute.ActiveCharacterAvatar -> LocalAssetPayload(webpMagic, "image/webp")
                LocalAssetRoute.LegacyUserAvatar("My User.png") -> LocalAssetPayload(gifMagic, "image/gif")
                LocalAssetRoute.MediaBlob("m1") -> LocalAssetPayload(jpegMagic, "image/jpeg")
                else -> null
            }
        }
        val interceptor = WebViewRequestInterceptor(
            cardResource = { path ->
                if (path == "/card/doc-1") WebViewRequestInterceptor.VirtualWebResource("<h1>ok</h1>".toByteArray(), "text/html")
                else null
            },
            localAssetResolver = resolver,
        )

        // Existing shell & card routes remain untouched
        val index = interceptor.intercept("$HOST_ORIGIN/index.html", mainFrame = true).resource
        assertNotNull(index)
        assertEquals(200, index!!.statusCode)
        assertEquals("text/html", index.mimeType)

        val bootstrap = interceptor.intercept("$HOST_ORIGIN/bootstrap.js").resource
        assertNotNull(bootstrap)
        assertEquals(200, bootstrap!!.statusCode)
        assertEquals("application/javascript", bootstrap.mimeType)

        val card = interceptor.intercept("$HOST_ORIGIN/card/doc-1").resource
        assertNotNull(card)
        assertEquals(200, card!!.statusCode)

        // Matched local asset routes return 200 with exact bytes & MIME
        val bg = interceptor.intercept("$HOST_ORIGIN/assets/bg.png?v=1").resource
        assertNotNull(bg)
        assertEquals(200, bg!!.statusCode)
        assertEquals("image/png", bg.mimeType)
        assertArrayEquals(pngMagic, bg.body)

        val charAvatar = interceptor.intercept("$HOST_ORIGIN/avatar/char").resource
        assertNotNull(charAvatar)
        assertEquals(200, charAvatar!!.statusCode)
        assertEquals("image/webp", charAvatar.mimeType)

        val userAvatar = interceptor.intercept("$HOST_ORIGIN/User%20Avatars/My%20User.png").resource
        assertNotNull(userAvatar)
        assertEquals(200, userAvatar!!.statusCode)
        assertEquals("image/gif", userAvatar.mimeType)

        val media = interceptor.intercept("$HOST_ORIGIN/media/m1").resource
        assertNotNull(media)
        assertEquals(200, media!!.statusCode)
        assertEquals("image/jpeg", media.mimeType)

        // Unmatched local asset routes & traversal attempts return 404 empty body
        for (missingUrl in listOf(
            "$HOST_ORIGIN/assets/does-not-exist.png",
            "$HOST_ORIGIN/assets/../secret.txt",
            "$HOST_ORIGIN/assets/%2e%2e/secret.txt",
            "$HOST_ORIGIN/card-assets/char-x/missing.webp",
            "$HOST_ORIGIN/characters/Ghost.png",
            "$HOST_ORIGIN/User%20Avatars/Unknown.png",
            "$HOST_ORIGIN/avatar/user",
            "$HOST_ORIGIN/media/missing",
        )) {
            val res = interceptor.intercept(missingUrl).resource
            assertNotNull(res, "Expected 404 VirtualWebResource for $missingUrl")
            assertEquals(404, res!!.statusCode, "Expected 404 for $missingUrl")
            assertEquals(0, res.body.size, "Expected empty body for 404 on $missingUrl")
        }

        // External HTTP/HTTPS URLs MUST NEVER be intercepted (decision.resource == null -> Chromium handles directly)
        for (externalUrl in listOf(
            "https://example.com/a.png",
            "http://example.com/assets/bg.png",
            "https://cdn.jsdelivr.net/npm/vue@3.5.13/dist/vue.global.prod.js",
            "https://images.unsplash.com/photo-12345",
        )) {
            assertNull(
                interceptor.intercept(externalUrl).resource,
                "External URL must pass through to Chromium untouched: $externalUrl",
            )
        }
    }

    @Test
    fun `WebViewHostCoordinator accepts asset context updates without attached host`() {
        val coordinator = WebViewHostCoordinator { }
        coordinator.updateAssetContext(CharacterId("c1"), PersonaId("p1"))
        coordinator.updateAssetContext(null, null)
        assertEquals(0L, coordinator.hostGeneration.value)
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
