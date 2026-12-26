package com.stmini.app.platform

import com.stmini.core.model.AudioChannelKind
import com.stmini.core.model.AudioRepeatMode
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ExpressionDisplayMode
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class Batch9ExpressionAndAudioPlayerTest {
    private object StubClock : Clock { var now = 1700000000000L; override fun nowEpochMs() = now }

    private fun spriteStore(dir: File) =
        ExpressionSpriteStore(RecoverableBlobStore(File(dir, "blobs"), StubClock), StubClock)

    @Test
    fun `sprite save reload resolve fallback delete and orphan cleanup`(@TempDir dir: File) {
        val store = spriteStore(dir)
        val b1 = ByteArray(128) { 1 }
        val b2 = ByteArray(256) { 2 }
        val neutral = (store.saveSprite("char-a", "neutral", "neutral.png", b1) as DomainResult.Ok).value
        val joy = (store.saveSprite("char-a", "开心", "happy.png", b2) as DomainResult.Ok).value
        assertEquals("joy", joy.emotion)

        // Reload from persistent BlobStore.
        val reloaded = spriteStore(dir)
        reloaded.reload()
        assertEquals("joy", reloaded.resolveSprite("char-a", "joy")?.emotion)
        assertEquals("neutral", reloaded.resolveSprite("char-a", "sadness")?.emotion) // falls back to default neutral
        assertNotNull(reloaded.resolveSprite("char-a", "wink"))

        // Strict characterId isolation.
        assertNull(reloaded.resolveSprite("char-b", "joy"))

        // Replace joy -> old blob removed, new blob kept.
        val b3 = ByteArray(512) { 3 }
        val joy2 = (reloaded.saveSprite("char-a", "joy", "joy2.png", b3) as DomainResult.Ok).value
        assertNull(reloaded.readSpriteBytes(joy.blobKey))
        assertArrayEquals(b3, reloaded.readSpriteBytes(joy2.blobKey))
        assertEquals(setOf(neutral.blobKey, joy2.blobKey), reloaded.referencedBlobKeys())

        reloaded.setDisplayMode(ExpressionDisplayMode.VISUAL_NOVEL)
        reloaded.setAutoDetect(false)
        reloaded.setSpriteHeightDp(300)
        val again = spriteStore(dir)
        assertEquals(ExpressionDisplayMode.VISUAL_NOVEL, again.config.value.displayMode)
        assertFalse(again.config.value.autoDetectFromReply)
        assertEquals(300, again.config.value.spriteHeightDp)

        again.deleteSprite("char-a", "joy")
        assertNull(again.readSpriteBytes(joy2.blobKey))
        assertEquals(setOf(neutral.blobKey), again.referencedBlobKeys())
    }

    @Test
    fun `sprite 12 MiB cap rejects oversized bytes without polluting state`(@TempDir dir: File) {
        val store = spriteStore(dir)
        val tooBig = ByteArray(ExpressionSpriteStore.MAX_SPRITE_BYTES + 1)
        val res = store.saveSprite("char-a", "joy", "big.png", tooBig)
        assertTrue(res is DomainResult.Err)
        assertTrue(store.config.value.spritesFor("char-a").isEmpty())
        assertTrue(store.referencedBlobKeys().isEmpty())
    }

    private fun player(dir: File): Pair<RecoverableBlobStore, AndroidBgmAmbientPlayer> {
        val blob = RecoverableBlobStore(File(dir, "blobs"), StubClock)
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        // playerFactory throwing guarantees pure JVM state-machine path.
        val p = AndroidBgmAmbientPlayer(blob, context = null, cacheDirOverride = cacheDir, clock = StubClock, playerFactory = { null })
        return blob to p
    }

    @Test
    fun `dual channel player state machine playlist repeat volume mute and persistence`(@TempDir dir: File) {
        val (blob, p) = player(dir)
        assertTrue(p.addUrlTrack(AudioChannelKind.BGM, "https://example.com/a.mp3", "A"))
        p.addUrlTrack(AudioChannelKind.BGM, "https://example.com/b.mp3", "B")
        p.addUrlTrack(AudioChannelKind.AMBIENT, "https://example.com/rain.mp3", "Rain")

        p.play(AudioChannelKind.BGM)
        p.play(AudioChannelKind.AMBIENT)
        assertTrue(p.state.value.bgm.playing)
        assertTrue(p.state.value.ambient.playing)
        assertEquals("A", p.state.value.bgm.currentTrack?.title)

        p.next(AudioChannelKind.BGM)
        assertEquals("B", p.state.value.bgm.currentTrack?.title)
        assertTrue(p.state.value.ambient.playing, "BGM next must not affect ambient")

        p.next(AudioChannelKind.BGM) // LOOP_LIST wraps to A
        assertEquals(0, p.state.value.bgm.currentIndex)

        p.setRepeatMode(AudioChannelKind.BGM, AudioRepeatMode.LOOP_ONE)
        assertEquals(AudioRepeatMode.LOOP_ONE, p.state.value.bgm.repeatMode)
        p.setVolume(AudioChannelKind.BGM, 2.5f)
        assertEquals(1.0f, p.state.value.bgm.volume)
        p.setVolume(AudioChannelKind.AMBIENT, 0.2f)
        p.setMuted(AudioChannelKind.AMBIENT, true)
        assertTrue(p.state.value.ambient.muted)
        assertFalse(p.state.value.bgm.muted)

        p.pause(AudioChannelKind.AMBIENT)
        assertFalse(p.state.value.ambient.playing)
        assertTrue(p.state.value.bgm.playing)

        // Persisted config survives new instance.
        val p2 = AndroidBgmAmbientPlayer(blob, context = null, cacheDirOverride = File(dir, "cache"), clock = StubClock, playerFactory = { null })
        assertEquals(2, p2.state.value.bgm.playlist.size)
        assertEquals(1, p2.state.value.ambient.playlist.size)
        assertEquals(1.0f, p2.state.value.bgm.volume)
        assertEquals(0.2f, p2.state.value.ambient.volume)
        assertTrue(p2.state.value.ambient.muted)
        assertFalse(p2.state.value.bgm.playing, "Restored player starts paused until user plays")

        // removeTrack cleans unreferenced local audio blob.
        val local = (p.saveLocalTrack(AudioChannelKind.BGM, "piano.mp3", ByteArray(1024) { 7 }) as DomainResult.Ok).value
        assertNotNull(local.blobKey)
        assertTrue(p.referencedBlobKeys().contains(local.blobKey))
        p.removeTrack(AudioChannelKind.BGM, local.id)
        assertFalse(p.referencedBlobKeys().contains(local.blobKey))
        assertNull(blob.read(local.blobKey!!))

        p.release()
        p.release()
        p.play(AudioChannelKind.BGM) // no-op after release, no crash
    }

    @Test
    fun `tavern audio events and slash commands map cleanly`(@TempDir dir: File) {
        val (_, p) = player(dir)
        assertTrue(p.handleTavernAudioEvent("bgm", "playAudio", buildJsonObject { put("url", JsonPrimitive("https://example.com/x.mp3")); put("title", JsonPrimitive("X")) }))
        assertTrue(p.state.value.bgm.playing)
        assertEquals("X", p.state.value.bgm.currentTrack?.title)

        assertTrue(p.handleTavernAudioEvent("ambient", "setAudioSettings", buildJsonObject {
            put("settings", buildJsonObject { put("volume", JsonPrimitive(50)); put("mode", JsonPrimitive("shuffle")) })
        }))
        assertEquals(0.5f, p.state.value.ambient.volume)
        assertEquals(AudioRepeatMode.SHUFFLE, p.state.value.ambient.repeatMode)

        assertTrue(p.applyTavernAudioCommand(AudioChannelKind.BGM, "pause", "{}"))
        assertFalse(p.state.value.bgm.playing)

        assertTrue(p.executeSlashAudio("/audio bgm play https://example.com/y.mp3").contains("开始播放"))
        assertTrue(p.state.value.bgm.playing)
        assertTrue(p.executeSlashAudio("/audio bgm volume 40").contains("40%"))
        assertEquals(0.4f, p.state.value.bgm.volume, 0.001f)
        assertTrue(p.executeSlashAudio("/audio ambient stop").contains("环境音 已停止"))
        assertTrue(p.executeSlashAudio("/audio bgm list").contains("列表"))
        assertTrue(p.executeSlashAudio("status").contains("BGM"))
    }
}
