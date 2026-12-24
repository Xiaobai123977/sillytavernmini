package com.stmini.core.storage.repository

import com.stmini.core.model.*
import com.stmini.core.storage.codec.CardCodecFacade
import com.stmini.core.storage.codec.DecodedCard
import com.stmini.core.storage.codec.ZipItem
import com.stmini.core.storage.codec.ZipSupport
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.Deflater

class CharacterAvatarRepositoryTest {
    private class TestClock(var now: Long = 100L) : Clock { override fun nowEpochMs() = now++ }
    private class TestIds : IdGenerator {
        private var seq = 0
        override fun nextId(prefix: String) = "$prefix-${++seq}"
        override fun nextToken(bytes: Int) = "tok"
    }

    private fun minimalPng(): ByteArray {
        val out = ByteArrayOutputStream()
        // PNG signature
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            val len = data.size
            out.write(byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
            out.write(typeBytes)
            out.write(data)
            val crc = CRC32().apply { update(typeBytes); update(data) }.value
            out.write(byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte()))
        }
        // 1x1 RGB IHDR
        chunk("IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0))
        val deflater = Deflater()
        deflater.setInput(byteArrayOf(0, 0x11, 0x22, 0x33))
        deflater.finish()
        val buf = ByteArray(64)
        val n = deflater.deflate(buf)
        chunk("IDAT", buf.copyOf(n))
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun buildPngCard(name: String): ByteArray {
        val doc = RawJsonDocument.fromJsonString("""{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"$name"}}""")
        val encoded = CardCodecFacade().encode(
            DecodedCard(
                doc,
                doc.root.toString().toByteArray(Charsets.UTF_8),
                CardContainerFormat.PNG,
                CardSpecVersion.V3,
                originalContainer = minimalPng(),
            ),
            CardContainerFormat.PNG,
        )
        return (encoded as DomainResult.Ok).value
    }

    private fun buildCharxCard(name: String, iconBytes: ByteArray): ByteArray {
        val cardJson = """
            {
              "spec": "chara_card_v3",
              "spec_version": "3.0",
              "data": {
                "name": "$name",
                "assets": [
                  {"type": "icon", "uri": "embeded://assets/icon/main.png", "name": "main", "ext": "png"},
                  {"type": "emotion", "uri": "embeded://assets/other/happy.png", "name": "happy", "ext": "png"}
                ]
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        return ZipSupport.write(
            listOf(
                ZipItem("card.json", cardJson),
                ZipItem("assets/icon/main.png", iconBytes),
                ZipItem("assets/other/happy.png", byteArrayOf(9, 9, 9)),
            ),
        )
    }

    @Test
    fun `reads png and charx avatars cleanly`() = runBlocking {
        val dir = Files.createTempDirectory("avatar-read").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(dir, clock)
            val repo = JvmCharacterRepository(store, clock, TestIds())

            val pngCard = buildPngCard("PngHero")
            val pngImported = (repo.importBytes(pngCard, "hero.png") as DomainResult.Ok).value.character
            assertTrue(pngImported.summary.hasAvatar)
            val pngAvatar = (repo.getAvatarBytes(pngImported.summary.id) as DomainResult.Ok).value
            assertNotNull(pngAvatar)
            assertArrayEquals(pngCard, pngAvatar)

            val iconBytes = minimalPng()
            val charxCard = buildCharxCard("CharxHero", iconBytes)
            val charxImported = (repo.importBytes(charxCard, "hero.charx") as DomainResult.Ok).value.character
            assertTrue(charxImported.summary.hasAvatar)
            val charxAvatar = (repo.getAvatarBytes(charxImported.summary.id) as DomainResult.Ok).value
            assertNotNull(charxAvatar)
            assertArrayEquals(iconBytes, charxAvatar)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `setAvatarBytes updates atomically, survives reload, clears, and delete leaves zero orphan blobs`() = runBlocking {
        val dir = Files.createTempDirectory("avatar-atomic").toFile()
        try {
            val clock = TestClock()
            val store = RecoverableBlobStore(dir, clock)
            val runner = JvmAssetTransactionRunner()
            val repo = JvmCharacterRepository(store, clock, TestIds(), transactionRunner = runner)

            val pngCard = buildPngCard("Alice")
            val imported = (repo.importBytes(pngCard, "alice.png") as DomainResult.Ok).value.character
            val id = imported.summary.id
            val avatarKey = JvmCharacterRepository.avatarBlobKey(id)

            // Custom avatar overrides original PNG and persists across reload
            val custom = byteArrayOf(1, 2, 3, 4, 5, 6)
            val updated = (repo.setAvatarBytes(id, custom) as DomainResult.Ok).value
            assertTrue(updated.summary.hasAvatar)
            assertTrue(avatarKey in store.listKeys())
            assertArrayEquals(custom, (repo.getAvatarBytes(id) as DomainResult.Ok).value)

            repo.reloadFromStore()
            assertArrayEquals(custom, (repo.getAvatarBytes(id) as DomainResult.Ok).value)

            // Clearing custom avatar removes blob and falls back to original PNG
            val cleared = (repo.setAvatarBytes(id, null) as DomainResult.Ok).value
            assertTrue(cleared.summary.hasAvatar)
            assertFalse(avatarKey in store.listKeys())
            assertArrayEquals(pngCard, (repo.getAvatarBytes(id) as DomainResult.Ok).value)

            // Set custom avatar again, then test transaction rollback keeps both record and blob
            assertTrue(repo.setAvatarBytes(id, custom) is DomainResult.Ok)
            assertTrue(avatarKey in store.listKeys())
            val rolledBack = runner.inTransaction {
                val del = repo.delete(id)
                assertTrue(del is DomainResult.Ok)
                DomainResult.Err(DomainError.Validation("force_rollback", "rollback"))
            }
            assertTrue(rolledBack is DomainResult.Err)
            assertTrue(avatarKey in store.listKeys())
            assertTrue(repo.get(id) is DomainResult.Ok)

            // Final committed delete removes both character and avatar blob (zero orphan)
            val deleted = runner.inTransaction { repo.delete(id) }
            assertTrue(deleted is DomainResult.Ok)
            assertFalse(avatarKey in store.listKeys())
            assertTrue(repo.get(id) is DomainResult.Err)
        } finally {
            dir.deleteRecursively()
        }
    }
}
