package com.stmini.app.feature.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatMarkdownExtractionTest {
    @Test
    fun `extracts fenced html block and strips backticks from visible markdown`() {
        val raw = """
            欢迎来到互动剧场！

            ```html
            <!doctype html>
            <html>
            <body><button id="go">点击</button></body>
            </html>
            ```

            请点击上方按钮继续。
        """.trimIndent()

        val extracted = extractHtmlCardBlocks(raw)
        assertEquals(1, extracted.htmlBlocks.size)
        assertTrue(extracted.htmlBlocks.single().startsWith("<!doctype html>"))
        assertFalse(extracted.htmlBlocks.single().contains("```"))
        assertTrue(extracted.visibleMarkdown.contains("欢迎来到互动剧场！"))
        assertTrue(extracted.visibleMarkdown.contains("请点击上方按钮继续。"))
        assertFalse(extracted.visibleMarkdown.contains("```html"))
        assertFalse(extracted.visibleMarkdown.contains("<button"))
    }

    @Test
    fun `extracts untagged fence when it contains html tags`() {
        val raw = """
            下面是状态栏：

            ```
            <style>.hp{color:red;}</style>
            <div class="hp">HP: 100</div>
            ```
        """.trimIndent()

        val extracted = extractHtmlCardBlocks(raw)
        assertEquals(1, extracted.htmlBlocks.size)
        assertTrue(extracted.htmlBlocks.single().contains("<style>"))
        assertTrue(extracted.htmlBlocks.single().contains("<div class=\"hp\">"))
        assertEquals("下面是状态栏：", extracted.visibleMarkdown)
    }

    @Test
    fun `extracts bare standalone html document without fences`() {
        val raw = "前缀说明\n<html><head><title>T</title></head><body><div>OK</div></body></html>\n后缀说明"
        val extracted = extractHtmlCardBlocks(raw)
        assertEquals(1, extracted.htmlBlocks.size)
        assertEquals("<html><head><title>T</title></head><body><div>OK</div></body></html>", extracted.htmlBlocks.single())
        assertTrue(extracted.visibleMarkdown.contains("前缀说明"))
        assertTrue(extracted.visibleMarkdown.contains("后缀说明"))
        assertFalse(extracted.visibleMarkdown.contains("<html>"))
    }

    @Test
    fun `preserves normal programming code blocks untouched`() {
        val raw = """
            示例代码：

            ```kotlin
            fun render() = "<html><body><div>not a card</div></body></html>"
            ```

            ```json
            {"html": "<div>keep</div>"}
            ```

            ```python
            print("<!doctype html>")
            ```
        """.trimIndent()

        val extracted = extractHtmlCardBlocks(raw)
        assertTrue(extracted.htmlBlocks.isEmpty())
        assertFalse(containsCommunityHtmlCard(raw))
        assertTrue(extracted.visibleMarkdown.contains("```kotlin"))
        assertTrue(extracted.visibleMarkdown.contains("```json"))
        assertTrue(extracted.visibleMarkdown.contains("```python"))
        assertTrue(extracted.visibleMarkdown.contains("not a card"))
    }

    @Test
    fun `parses gfm markdown tables cleanly`() {
        val md = """
            初始化清单：

            | # | 项目 | 说明 |
            |---|:---:|---:|
            | 1 | 角色 | 主角档案 |
            | 2 | 场景 | 港口夜晚 |

            完成。
        """.trimIndent()

        val blocks = parseMarkdownBlocks(md)
        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is MdBlock.Paragraph)
        val table = blocks[1] as MdBlock.Table
        assertEquals(listOf("#", "项目", "说明"), table.headers)
        assertEquals(2, table.rows.size)
        assertEquals(listOf("1", "角色", "主角档案"), table.rows[0])
        assertEquals(listOf("2", "场景", "港口夜晚"), table.rows[1])
        assertTrue(blocks[2] is MdBlock.Paragraph)
    }

    @Test
    fun `normalizes uneven gfm table row cell counts`() {
        val md = """
            | A | B | C |
            |---|---|---|
            | 1 | 2 |
            | 1 | 2 | 3 | 4 |
        """.trimIndent()

        val table = parseMarkdownBlocks(md).single() as MdBlock.Table
        assertEquals(listOf("1", "2", ""), table.rows[0])
        assertEquals(listOf("1", "2", "3"), table.rows[1])
    }
}
