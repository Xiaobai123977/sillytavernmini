package com.stmini.core.engine.tools

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.EditorGroupState
import com.stmini.core.model.EditorSnapshotScope
import com.stmini.core.model.LlmRequest
import com.stmini.core.model.PenDiffKind
import com.stmini.core.model.PenRewriteRequest
import com.stmini.core.model.PenSelectionRange
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch10BaiBaiPenAndOrganizationTest {

    private fun stubExecutor(response: String): suspend (LlmRequest) -> DomainResult<String> = { DomainResult.Ok(response) }

    private fun failingExecutor(): suspend (LlmRequest) -> DomainResult<String> = {
        DomainResult.Err(DomainError.LlmFailure(llmCode = com.stmini.core.model.LlmErrorCode.PROVIDER_ERROR, message = "boom", retryable = false, allowCredentialFailover = false))
    }

    // ---------- 无损精确替换 ----------

    @Test fun `applyReplacement preserves every byte outside the selection`() {
        val service = BaiBaiPenService(stubExecutor("x"))
        val full = "\u524d\u6587ABC\u540e\u6587\u4fdd\u6301\u4e0d\u53d8\u4e2d\u6587\u4e71\u7801\u65e5\u672c\u8a9e"
        val sel = PenSelectionRange(2, 5) // "ABC"
        val updated = service.applyReplacement(full, sel, "\u6539\u5199\u540e")
        assertEquals("\u524d\u6587\u6539\u5199\u540e\u540e\u6587\u4fdd\u6301\u4e0d\u53d8\u4e2d\u6587\u4e71\u7801\u65e5\u672c\u8a9e", updated)
        // 前后逐字节一致。
        assertTrue(updated.startsWith(full.substring(0, 2)))
        assertTrue(updated.endsWith(full.substring(5)))
    }

    @Test fun `rewrite with unchanged context outside selection is lossless`() = runBlocking {
        val full = "\u7b2c\u4e00\u6bb5\u3002\n\u7b2c\u4e8c\u6bb5\u9700\u8981\u6539\u5199\u3002\n\u7b2c\u4e09\u6bb5\u3002"
        val start = full.indexOf("\u7b2c\u4e8c")
        val end = full.indexOf("\u3002", start) + 1
        val service = BaiBaiPenService(stubExecutor("\u7b2c\u4e8c\u6bb5\u6539\u5199\u5b8c\u6210\u3002"))
        val result = service.rewrite(
            PenRewriteRequest("chat-1", "msg-1", full, PenSelectionRange(start, end), "\u6539\u5199"),
        )
        assertTrue(result is DomainResult.Ok)
        val ok = (result as DomainResult.Ok).value
        assertEquals(full.substring(0, start), ok.updatedFullText.substring(0, start))
        assertEquals(full.substring(end), ok.updatedFullText.substring(ok.rewrittenSelection.endIndex))
    }

    @Test fun `invalid selection bounds are rejected cleanly`() = runBlocking {
        val service = BaiBaiPenService(stubExecutor("y"))
        val full = "abc"
        val invalid = listOf(
            PenSelectionRange(-1, 2),
            PenSelectionRange(2, 2),
            PenSelectionRange(2, 1),
            PenSelectionRange(0, 4),
        )
        invalid.forEach { sel ->
            val r = service.rewrite(PenRewriteRequest("chat-1", "msg-1", full, sel, "\u6539\u5199"))
            assertTrue(r is DomainResult.Err, "expected Err for $sel")
            assertTrue((r as DomainResult.Err).error is DomainError.Validation)
        }
        // 空指令同样被拒绝。
        val r = service.rewrite(PenRewriteRequest("chat-1", "msg-1", full, PenSelectionRange(0, 1), "   "))
        assertTrue(r is DomainResult.Err)
    }

    @Test fun `executor errors propagate without crash`() = runBlocking {
        val service = BaiBaiPenService(failingExecutor())
        val r = service.rewrite(PenRewriteRequest("chat-1", "msg-1", "abc", PenSelectionRange(0, 1), "\u6539\u5199"))
        assertTrue(r is DomainResult.Err)
    }

    // ---------- 输出净化 ----------

    @Test fun `sanitize strips fenced code blocks wrapping quotes and rewrite tags`() {
        val service = BaiBaiPenService(stubExecutor(""))
        assertEquals("\u7eaf\u51c0\u6587\u672c", service.sanitizeRewriteOutput("\u7eaf\u51c0\u6587\u672c"))
        assertEquals("\u7eaf\u51c0\u6587\u672c", service.sanitizeRewriteOutput("\n\u7eaf\u51c0\u6587\u672c\n"))
        // 围栏 + 语言标注。
        val fenced = "\u0060\u0060\u0060kotlin\n\u7eaf\u51c0\u6587\u672c\n\u0060\u0060\u0060"
        assertEquals("\u7eaf\u51c0\u6587\u672c", service.sanitizeRewriteOutput(fenced))
        // 包裹引号。
        assertEquals("\u7eaf\u51c0\u6587\u672c", service.sanitizeRewriteOutput("\"\u7eaf\u51c0\u6587\u672c\""))
        assertEquals("\u7eaf\u51c0\u6587\u672c", service.sanitizeRewriteOutput("\u201c\u7eaf\u51c0\u6587\u672c\u201d"))
        // rewrite 标签。
        assertEquals("\u7eaf\u51c0\u6587\u672c", service.sanitizeRewriteOutput("<rewrite>\u7eaf\u51c0\u6587\u672c</rewrite>"))
        assertEquals("", service.sanitizeRewriteOutput("   "))
    }

    // ---------- Diff ----------

    @Test fun `diff segments reconstruct both original and rewritten exactly`() {
        val service = BaiBaiPenService(stubExecutor(""))
        val cases = listOf(
            "same" to "same",
            "old line\nkept line\nanother old" to "new line\nkept line\nanother new",
            "\u524d\u7f00\u4e0d\u53d8\u4e2d\u6bb5\u843d\u4e0d\u540c\u540e\u7f00\u4e0d\u53d8" to "\u524d\u7f00\u4e0d\u53d8\u5b8c\u5168\u65b0\u7684\u5185\u5bb9\u540e\u7f00\u4e0d\u53d8",
            "" to "only added",
            "only removed" to "",
        )
        cases.forEach { (o, n) ->
            val segs = service.computeDiff(o, n)
            val rebuiltOriginal = segs.filter { it.kind != PenDiffKind.ADDED }.joinToString("") { it.text }
            val rebuiltRewritten = segs.filter { it.kind != PenDiffKind.REMOVED }.joinToString("") { it.text }
            assertEquals(o, rebuiltOriginal, "original reconstruction failed for: $o -> $n")
            assertEquals(n, rebuiltRewritten, "rewritten reconstruction failed for: $o -> $n")
        }
        // 相同文本为全 UNCHANGED。
        assertTrue(service.computeDiff("same", "same").all { it.kind == PenDiffKind.UNCHANGED })
    }

    @Test fun `diff for single-line short text is one removed plus one added`() {
        val service = BaiBaiPenService(stubExecutor(""))
        val segs = service.computeDiff("\u65e7\u6587\u672c", "\u65b0\u6587\u672c")
        assertTrue(segs.any { it.kind == PenDiffKind.REMOVED && it.text.contains("\u65e7") })
        assertTrue(segs.any { it.kind == PenDiffKind.ADDED && it.text.contains("\u65b0") })
    }

    // ---------- 分组推断 / 折叠 ----------

    @Test fun `group name inference honors override bracket prefixes slash and default`() {
        assertEquals("\u6218\u6597", EditorOrganizationHelpers.inferGroupName("x", "\u6218\u6597"))
        assertEquals("\u6218\u6597", EditorOrganizationHelpers.inferGroupName("\u3010\u6218\u6597\u3011\u8f93\u51fa\u5f15\u5bfc", null))
        assertEquals("\u6218\u6597", EditorOrganizationHelpers.inferGroupName("[\u6218\u6597]\u8f93\u51fa\u5f15\u5bfc", null))
        assertEquals("\u6218\u6597", EditorOrganizationHelpers.inferGroupName("\u6218\u6597/\u8f93\u51fa\u5f15\u5bfc", null))
        assertEquals(EditorOrganizationHelpers.DEFAULT_GROUP, EditorOrganizationHelpers.inferGroupName("\u666e\u901a\u540d\u79f0", null))
        assertEquals(EditorOrganizationHelpers.DEFAULT_GROUP, EditorOrganizationHelpers.inferGroupName("", null))
        // 空白 override 回落到前缀推断。
        assertEquals("\u6218\u6597", EditorOrganizationHelpers.inferGroupName("\u3010\u6218\u6597\u3011x", "  "))
    }

    @Test fun `groupItems produces deterministic ordered buckets with collapse flags`() {
        val items = listOf(
            EditorOrganizationHelpers.GroupableItem("a", "\u3010\u6218\u6597\u3011A"),
            EditorOrganizationHelpers.GroupableItem("b", "\u5bf9\u8bdd/B"),
            EditorOrganizationHelpers.GroupableItem("c", "\u3010\u6218\u6597\u3011C"),
            EditorOrganizationHelpers.GroupableItem("d", "\u65e0\u524d\u7f00"),
        )
        val state = EditorGroupState(EditorSnapshotScope.PRESET, "t", collapsedGroups = setOf("\u5bf9\u8bdd"))
        val buckets = EditorOrganizationHelpers.groupItems(items, { it.id }, { it.name }, state)
        assertEquals(listOf("\u6218\u6597", "\u5bf9\u8bdd", EditorOrganizationHelpers.DEFAULT_GROUP), buckets.map { it.group })
        assertEquals(listOf("a", "c"), buckets[0].itemIds)
        assertFalse(buckets[0].collapsed)
        assertTrue(buckets[1].collapsed)
        assertEquals(listOf("d"), buckets[2].itemIds)
    }

    // ---------- moveItem 重排 ----------

    @Test fun `moveItem and friends are bounds safe and correct`() {
        val list = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "a", "c", "d"), EditorOrganizationHelpers.moveItem(list, 0, 1))
        assertEquals(listOf("b", "c", "a", "d"), EditorOrganizationHelpers.moveItem(list, 0, 2))
        assertEquals(listOf("b", "c", "d", "a"), EditorOrganizationHelpers.moveItem(list, 0, 3))
        assertEquals(list, EditorOrganizationHelpers.moveItem(list, 0, 0))
        assertEquals(list, EditorOrganizationHelpers.moveItem(list, -1, 2))
        assertEquals(list, EditorOrganizationHelpers.moveItem(list, 0, 9))
        assertEquals(listOf("b", "a", "c", "d"), EditorOrganizationHelpers.moveItemUp(list, 1))
        assertEquals(list, EditorOrganizationHelpers.moveItemUp(list, 0))
        assertEquals(listOf("a", "c", "b", "d"), EditorOrganizationHelpers.moveItemDown(list, 1))
        assertEquals(list, EditorOrganizationHelpers.moveItemDown(list, 3))
        assertEquals(listOf("d", "a", "b", "c"), EditorOrganizationHelpers.moveItemToTop(list, 3))
        assertEquals(listOf("a", "b", "c", "d"), EditorOrganizationHelpers.moveItemToTop(list, -5))
        assertEquals(listOf("a", "b", "c", "d"), EditorOrganizationHelpers.moveItemToBottom(list, 9))
        assertEquals(listOf("b", "c", "d", "a"), EditorOrganizationHelpers.moveItemToBottom(list, 0))
    }

    // ---------- 快照校验 ----------

    @Test fun `snapshot payload validation rejects empty and unbalanced json`() {
        assertNull(EditorOrganizationHelpers.validateSnapshotPayload("{}"))
        assertNull(EditorOrganizationHelpers.validateSnapshotPayload("[1, 2, {\"a\": \"b\"}]"))
        // 字符串内的括号不算。
        assertNull(EditorOrganizationHelpers.validateSnapshotPayload("{\"text\": \"\u4e0d\u914d\u4e86 {\"}"))
        assertNotNull(EditorOrganizationHelpers.validateSnapshotPayload(""))
        assertNotNull(EditorOrganizationHelpers.validateSnapshotPayload("   "))
        assertNotNull(EditorOrganizationHelpers.validateSnapshotPayload("{"))
        assertNotNull(EditorOrganizationHelpers.validateSnapshotPayload("}"))
        assertNotNull(EditorOrganizationHelpers.validateSnapshotPayload("["))
        assertNotNull(EditorOrganizationHelpers.validateSnapshotPayload("{]}"))
    }

    @Test fun `createSnapshotEntry trims labels and generates fallback ids`() {
        val e1 = EditorOrganizationHelpers.createSnapshotEntry(" snap-1 ", EditorSnapshotScope.PRESET, " target ", "  \u8c03\u6574\u524d  ", "{}", 3, 123L)
        assertEquals("snap-1", e1.id)
        assertEquals("target", e1.targetKey)
        assertEquals("\u8c03\u6574\u524d", e1.label)
        assertEquals(3, e1.itemCount)

        val e2 = EditorOrganizationHelpers.createSnapshotEntry("", EditorSnapshotScope.REGEX, "", "", "{}", 0, 456L)
        assertEquals("snap-456", e2.id)
        assertEquals("default", e2.targetKey)
        assertEquals("\u672a\u547d\u540d\u5feb\u7167", e2.label)

        assertThrows(IllegalArgumentException::class.java) {
            EditorOrganizationHelpers.createSnapshotEntry("x", EditorSnapshotScope.PRESET, "t", "l", "{", 0, 1L)
        }
    }
}
