package com.stmini.core.runtime.xiaobaix.tasks

import com.stmini.core.model.ChatId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.RuntimeStatePersistencePort
import com.stmini.core.runtime.ExtensionDocumentStoreImpl
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch6XiaobaiTemplateAndProgressTest {
    private class MemoryPersistence : RuntimeStatePersistencePort {
        val data = linkedMapOf<String, ByteArray>()
        override suspend fun load(key: String): ByteArray? = data[key]?.copyOf()
        override suspend fun save(key: String, bytes: ByteArray) { data[key] = bytes.copyOf() }
        override suspend fun delete(key: String) { data.remove(key) }
    }

    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(15_000) { block() } }

    @Test
    fun `detects tagged status card fenced marker templates and character card templates`() {
        val message = """
            前言
            [状态]
            HP: [[hp]]
            心情: {{ mood }}
            称号: <<title>>
            [/状态]
            <status>ATK: 10</status>
            <template><div class="card">{{name}}</div></template>
            <!-- template:面板 --><!-- /template -->
            ```template
            HP: [[hp]]
            ```
            [card]
            卡面内容
            [/card]
        """.trimIndent()
        val detected = XiaobaiMessageTemplateEngine.detectTemplatesStatic(message)
        assertTrue(detected.size >= 5, "expected >= 5 detected templates, got " + detected.map { it.kind })
        assertTrue(detected.any { it.kind == XiaobaiMessageTemplateKind.STATUS_BLOCK })
        assertTrue(detected.any { it.kind == XiaobaiMessageTemplateKind.CARD_TEMPLATE })
        assertTrue(detected.any { it.kind == XiaobaiMessageTemplateKind.FENCED_TEMPLATE })
        assertTrue(detected.any { it.kind == XiaobaiMessageTemplateKind.TAG_BLOCK })
        val status = detected.first { it.kind == XiaobaiMessageTemplateKind.STATUS_BLOCK && it.tag == "状态" }
        assertEquals("HP: [[hp]]", status.body.trim().lines().first().trim())

        val placeholders = XiaobaiMessageTemplateEngine.extractPlaceholdersStatic("[[hp]] {{ mood }} <<title>> [[hp]]")
        assertEquals(listOf("hp", "mood", "title"), placeholders)

        val rendered = XiaobaiMessageTemplateEngine.renderPreviewStatic(
            "[状态]HP: [[hp]]\n心情: {{ mood }}\n称号: <<title>>[/状态]",
            mapOf("hp" to "99", "mood" to "平静", "title" to "旅人"),
        )
        assertEquals("[状态]HP: 99\n心情: 平静\n称号: 旅人[/状态]", rendered)
        val missing = XiaobaiMessageTemplateEngine.renderPreviewStatic("HP: [[hp]] / {{mp}}", mapOf("hp" to "5"), "?")
        assertEquals("HP: 5 / ?", missing)

        val card = RawJsonDocument.fromJsonString(
            """{"data":{"name":"Hero","first_mes":"[状态]HP: 10[/状态]","extensions":{"xiaobaix-template":{"template":"<div class=\"card\">{{name}}</div>","enabled":true}}}}""",
        )
        val fromCard = XiaobaiMessageTemplateEngine.detectFromCharacterCardStatic(card)
        assertTrue(fromCard.any { it.kind == XiaobaiMessageTemplateKind.CARD_TEMPLATE && it.title == "角色卡模板" })
        assertTrue(fromCard.any { it.title.contains("开场白") && it.kind == XiaobaiMessageTemplateKind.STATUS_BLOCK })
        assertTrue(fromCard.any { it.placeholders.contains("name") })
    }

    @Test
    fun `message preview strips markup without mutating persisted text`() {
        val original = "<div class=\"card\">**你好**  &amp;  {{name}}\n第二行 <b>加粗</b></div>"
        val snapshot = original
        val preview = XiaobaiMessageTemplateEngine.previewMessageStatic(original, 12)
        assertFalse(preview.excerpt.contains("<div"))
        assertFalse(preview.excerpt.contains("**"))
        assertTrue(preview.excerpt.contains("你好"))
        assertTrue(preview.excerpt.contains("&"))
        assertTrue(preview.charCount > 0)
        assertEquals(2, preview.lineCount)
        assertTrue(preview.excerpt.endsWith("…"))
        assertEquals(snapshot, original)
        assertEquals(0, XiaobaiMessageTemplateEngine.previewMessageStatic("   ").charCount)
        assertEquals(0, XiaobaiMessageTemplateEngine.previewMessageStatic("plain").templateCount)
    }

    @Test
    fun `templates persist user and character scopes with bounded content and json roundtrip`() = run {
        val persistence = MemoryPersistence()
        val engine = XiaobaiMessageTemplateEngine(ExtensionDocumentStoreImpl(persistence))
        val userSaved = engine.saveTemplate(
            XiaobaiMessageTemplate(
                id = "u1",
                name = "状态模板",
                scope = XiaobaiMessageTemplateScope.USER,
                kind = XiaobaiMessageTemplateKind.STATUS_BLOCK,
                content = "[状态]HP: [[hp]][/状态]",
                defaultFields = mapOf("hp" to "100"),
            ),
        )
        assertTrue(userSaved is DomainResult.Ok)
        val charSaved = engine.saveTemplate(
            XiaobaiMessageTemplate(
                id = "c1",
                name = "角色卡片",
                scope = XiaobaiMessageTemplateScope.CHARACTER,
                ownerId = "char-1",
                kind = XiaobaiMessageTemplateKind.CARD_TEMPLATE,
                content = "<template><div class=\"card\">{{name}}</div></template>",
                defaultFields = mapOf("name" to "Hero"),
            ),
        )
        assertTrue(charSaved is DomainResult.Ok)
        assertTrue(
            engine.saveTemplate(
                XiaobaiMessageTemplate(name = "无归属", scope = XiaobaiMessageTemplateScope.CHARACTER, content = "x"),
            ) is DomainResult.Err,
        )
        assertTrue(engine.saveTemplate(XiaobaiMessageTemplate(name = "空", content = " ")) is DomainResult.Err)

        val reloaded = XiaobaiMessageTemplateEngine(ExtensionDocumentStoreImpl(persistence))
        val loaded = (reloaded.listTemplates() as DomainResult.Ok).value
        assertEquals(setOf("u1", "c1"), loaded.map { it.id }.toSet())
        assertEquals("100", loaded.first { it.id == "u1" }.defaultFields["hp"])
        assertEquals("char-1", loaded.first { it.id == "c1" }.ownerId)

        val exported = (reloaded.exportJson() as DomainResult.Ok).value
        assertTrue(exported.contains("xiaobaix-message-templates"))
        assertTrue(exported.contains("状态模板"))
        val roundtripEngine = XiaobaiMessageTemplateEngine(ExtensionDocumentStoreImpl())
        val imported = (roundtripEngine.importJson(exported, replace = true) as DomainResult.Ok).value
        assertEquals(2, imported.size)
        assertEquals("hp", XiaobaiMessageTemplateEngine.extractPlaceholdersStatic(imported.first { it.id == "u1" }.content).joinToString(","))
        val legacy = (roundtripEngine.importJson("""{"name":"旧模板","template":"<div>{{name}}</div>"}""") as DomainResult.Ok).value
        assertTrue(legacy.any { it.name == "旧模板" && it.content.contains("{{name}}") })
        assertTrue(reloaded.importJson("not-json") is DomainResult.Err)

        val longContent = "A".repeat(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS + 50)
        val capped = (reloaded.saveTemplate(XiaobaiMessageTemplate(name = "超长", content = longContent)) as DomainResult.Ok).value
        assertEquals(XiaobaiMessageTemplateEngine.MAX_TEMPLATE_CONTENT_CHARS, capped.content.length)
        assertTrue(reloaded.deleteTemplate("u1") is DomainResult.Ok)
        assertTrue(reloaded.deleteTemplate("u1") is DomainResult.Err)
    }

    @Test
    fun `reply progress tracks phases throttle elapsed tokens and strictly resets`() {
        var now = 10_000L
        val tracker = XiaobaiReplyProgressTracker(clock = { now }, throttleMs = 100L, tokenEstimateDivisor = 4)
        val chat = ChatId("chat-progress")
        val started = tracker.start(chat, XiaobaiReplyProgressPhase.PREPARING, "req-1")
        assertTrue(started.active)
        assertEquals(XiaobaiReplyProgressPhase.PREPARING, started.phase)
        assertEquals("准备中…", started.statusText)
        assertEquals(0, started.estimatedTokens)

        now = 10_040L
        assertTrue(tracker.onStream(chat, "", "思考中呀"))
        var snapshot = tracker.snapshot.value
        assertEquals(XiaobaiReplyProgressPhase.THINKING, snapshot.phase)
        assertEquals(4, snapshot.thinkingCharCount)
        assertEquals(1, snapshot.estimatedTokens)
        assertEquals("思考中 · 已思考 4 字", snapshot.statusText)
        assertEquals(40L, snapshot.elapsedMs)

        now = 10_060L
        assertTrue(tracker.onStream(chat, "a", ""))
        assertEquals(XiaobaiReplyProgressPhase.STREAMING, tracker.snapshot.value.phase)
        assertEquals(1, tracker.snapshot.value.charCount)
        now = 10_080L
        assertFalse(tracker.onStream(chat, "ab", ""))
        assertEquals(1, tracker.snapshot.value.charCount)
        now = 10_180L
        assertTrue(tracker.onStream(chat, "你好世界", ""))
        snapshot = tracker.snapshot.value
        assertEquals(XiaobaiReplyProgressPhase.STREAMING, snapshot.phase)
        assertEquals(4, snapshot.charCount)
        assertEquals(0, snapshot.thinkingCharCount)
        assertEquals(1, snapshot.estimatedTokens)
        assertEquals("正在回复 · 已生成 4 字", snapshot.statusText)
        assertEquals(180L, snapshot.elapsedMs)

        now = 10_300L
        assertTrue(tracker.tick(chat))
        assertEquals(300L, tracker.snapshot.value.elapsedMs)
        assertTrue(tracker.markPhase(chat, XiaobaiReplyProgressPhase.RENDERING))
        assertEquals("正在整理回复…", tracker.snapshot.value.statusText)

        assertTrue(tracker.complete(chat))
        assertEquals(XiaobaiReplyProgressSnapshot(), tracker.snapshot.value)
        assertFalse(tracker.onStream(chat, "late", "late"))

        tracker.start(chat, XiaobaiReplyProgressPhase.STREAMING, "req-2")
        now = 10_350L
        assertTrue(tracker.cancel(chat))
        assertEquals(XiaobaiReplyProgressSnapshot(), tracker.snapshot.value)

        tracker.start(chat, XiaobaiReplyProgressPhase.PREPARING, "req-3")
        assertTrue(tracker.fail(chat, "boom"))
        assertEquals(XiaobaiReplyProgressSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun `reply progress ignores cross chat streams and resets on chat switch`() {
        var now = 20_000L
        val tracker = XiaobaiReplyProgressTracker(clock = { now }, throttleMs = 50L)
        val chatA = ChatId("chat-a")
        val chatB = ChatId("chat-b")
        tracker.start(chatA, XiaobaiReplyProgressPhase.THINKING, "req-a")
        assertFalse(tracker.onStream(chatB, "wrong chat", ""))
        assertEquals(chatA, tracker.snapshot.value.chatId)
        assertTrue(tracker.isActiveFor(chatA))
        assertFalse(tracker.isActiveFor(chatB))
        assertTrue(tracker.resetForChatSwitch(chatB))
        assertEquals(XiaobaiReplyProgressSnapshot(), tracker.snapshot.value)
        assertFalse(tracker.resetForChatSwitch(chatB))
        tracker.start(chatB, XiaobaiReplyProgressPhase.STREAMING, "req-b")
        assertFalse(tracker.resetForChatSwitch(chatB))
        assertTrue(tracker.isActiveFor(chatB))
        tracker.start(chatA, XiaobaiReplyProgressPhase.PREPARING, "req-new")
        assertEquals(chatA, tracker.snapshot.value.chatId)
        assertEquals("req-new", tracker.snapshot.value.requestId)
        assertNotNull(tracker.snapshot.value.statusText.takeIf { it.isNotBlank() })
    }
}
