package com.stmini.core.storage.image

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class JvmImageGenRepositoryTest {
    private object StubClock : Clock { override fun nowEpochMs() = 1000L }

    @Test fun `persists config appearances and floor images across reloads and cleans chat on delete`(@TempDir dir: File) = runBlocking {
        val store = RecoverableBlobStore(dir, StubClock)
        val repo = JvmImageGenRepository(store)
        val cfg = ImageGenConfig(
            backend = ImageBackendKind.COMFYUI,
            autoPlanOnReply = true,
            autoGenerateImages = true,
            naiPlans = listOf(NaiPlan("p1", "Main", "official", activePreciseRefs = listOf(NaiPreciseRefConfig("ref1", 0.7, 0.8)))),
            preciseReferences = listOf(NaiPreciseRefItem("ref1", "Hero", "m1", PreciseReferenceType.CHARACTER, 0.7, 0.8)),
            comfyServers = listOf(ComfyServer("s1", "Local", "http://127.0.0.1:8188", 2)),
            comfyPresets = listOf(ComfyPreset("c1", "Comic", "s1", ComfyPresetKind.COMIC, ComfyPresetMode.CUSTOM, workflowJson = """{"1":{"class_type":"T","inputs":{"text":"%prompt%"}}}""")),
        )
        assertTrue(repo.saveConfig(cfg) is DomainResult.Ok)
        val global = listOf(CharAppearanceEntry("g1", "Alice", "global", hair = "silver hair", eyes = "blue eyes", locked = true))
        assertTrue(repo.saveGlobalAppearances(global) is DomainResult.Ok)
        val chatId = ChatId("chat-1")
        val chatApp = listOf(CharAppearanceEntry("a1", "Bob", "chat:chat-1", hair = "black hair", history = listOf(CharAppearanceChange(10L, "new", emptyMap(), mapOf("hair" to "black hair")))))
        assertTrue(repo.saveChatAppearances(chatId, chatApp) is DomainResult.Ok)
        val rec = FloorImageRecord("img-1", chatId, MessageId("m1"), prompt = "1girl, silver hair", status = ImageRecordStatus.READY, mediaId = "media-1", meta = ImageGenMeta(ImageBackendKind.NAI, "nai-diffusion-5-full"))
        assertTrue(repo.saveFloorImages(chatId, listOf(rec)) is DomainResult.Ok)

        val reloaded = JvmImageGenRepository(RecoverableBlobStore(dir, StubClock))
        assertEquals(cfg, reloaded.config.value)
        assertEquals(global, reloaded.globalAppearances.value)
        assertEquals(chatApp, reloaded.chatAppearances(chatId))
        assertEquals(listOf(rec), reloaded.floorImages.value[chatId])

        assertTrue(reloaded.deleteChat(chatId) is DomainResult.Ok)
        assertTrue(reloaded.chatAppearances(chatId).isEmpty())
        assertNull(reloaded.floorImages.value[chatId])
    }
}
