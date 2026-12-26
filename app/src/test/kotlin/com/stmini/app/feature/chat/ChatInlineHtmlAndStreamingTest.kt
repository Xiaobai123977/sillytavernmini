package com.stmini.app.feature.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration

class ChatInlineHtmlAndStreamingTest {

    @Test
    fun `details blocks parse natively with summary open attribute and embedded markdown`() {
        val raw = "前言\n<details><summary>状态栏</summary>HP: 100\n\n**加粗**</details>\n后记"
        val blocks = parseMarkdownBlocks(raw)
        assertEquals(MdBlock.Paragraph("前言"), blocks.first())
        val details = blocks.filterIsInstance<MdBlock.Details>().single()
        assertEquals("状态栏", details.summary)
        assertFalse(details.open)
        assertTrue(details.body.contains("HP: 100"))
        assertTrue(details.body.contains("**加粗**"))
        assertEquals(MdBlock.Paragraph("后记"), blocks.last())

        val open = parseMarkdownBlocks("<details open><summary>展开</summary>内容</details>").single() as MdBlock.Details
        assertTrue(open.open)
        assertEquals("展开", open.summary)
        assertEquals("内容", open.body)

        val openVal = parseMarkdownBlocks("<details open=\"open\"><summary>X</summary>Y</details>").single()
        assertTrue((openVal as MdBlock.Details).open)

        val implicit = parseMarkdownBlocks("<details><p>无 summary 正文</p></details>").single() as MdBlock.Details
        assertEquals("", implicit.summary)
        assertTrue(implicit.body.contains("无 summary 正文"))
    }

    @Test
    fun `multiple and nested details blocks remain structured`() {
        val blocks = parseMarkdownBlocks(
            "<details><summary>A</summary>a</details>\n<details><summary>B</summary>b</details>",
        )
        assertEquals(2, blocks.filterIsInstance<MdBlock.Details>().size)

        val nested = "<details><summary>外层</summary>外层正文<details><summary>内层</summary>内层正文</details>尾</details>"
        val outer = parseMarkdownBlocks(nested).single() as MdBlock.Details
        assertTrue(outer.body.contains("<details>"))
        val inner = parseMarkdownBlocks(outer.body).filterIsInstance<MdBlock.Details>().single()
        assertEquals("内层", inner.summary)
        assertTrue(inner.body.contains("内层正文"))
    }

    @Test
    fun `native block tags render as centered quote and divider blocks`() {
        val centered = parseMarkdownBlocks("<center>居中文字</center>").single() as MdBlock.Centered
        assertEquals("居中文字", centered.text)
        val quote = parseMarkdownBlocks("<blockquote>引用正文</blockquote>").single() as MdBlock.Quote
        assertEquals("引用正文", quote.text)
        assertTrue(parseMarkdownBlocks("<hr>").single() is MdBlock.Divider)
        assertTrue(parseMarkdownBlocks("<hr />").single() is MdBlock.Divider)
    }

    @Test
    fun `inline formatting tags become styled spans without raw html`() {
        val spans = parseInlineRichSpans("<b>粗</b><i>斜</i><u>下</u><s>删</s><code>码</code>")
        val text = spans.joinToString("") { it.text }
        assertEquals("粗斜下删码", text)
        assertFalse(text.contains("<"))
        assertTrue(spans.any { it.style.bold && it.text.contains("粗") })
        assertTrue(spans.any { it.style.italic && it.text.contains("斜") })
        assertTrue(spans.any { it.style.underline && it.text.contains("下") })
        assertTrue(spans.any { it.style.lineThrough && it.text.contains("删") })
        assertTrue(spans.any { it.style.monospace && it.text.contains("码") })
    }

    @Test
    fun `span style font mark small sub sup ruby link and image render faithfully`() {
        val styled = parseInlineRichSpans(
            "<span style=\"color:#ff0000; background-color:rgb(0, 255, 0); font-weight:bold; font-style:italic; text-decoration: underline line-through\">样式</span>",
        ).single()
        assertEquals("样式", styled.text)
        assertEquals(0xFFFF0000L, styled.style.colorArgb)
        assertEquals(0xFF00FF00L, styled.style.backgroundArgb)
        assertTrue(styled.style.bold)
        assertTrue(styled.style.italic)
        assertTrue(styled.style.underline)
        assertTrue(styled.style.lineThrough)

        val font = parseInlineRichSpans("<font color=\"red\">红</font>").single()
        assertEquals("红", font.text)
        assertEquals(0xFFFF0000L, font.style.colorArgb)

        val mark = parseInlineRichSpans("<mark>高亮</mark>").single()
        assertEquals("高亮", mark.text)
        assertNotNull(mark.style.backgroundArgb)

        val small = parseInlineRichSpans("<small>小字</small>").single()
        assertTrue(small.style.fontSizeScale < 1f)

        val subSpans = parseInlineRichSpans("H<sub>2</sub>O")
        val sub = subSpans.first { it.text == "2" }
        assertEquals(-1, sub.style.baseline)
        assertTrue(sub.style.fontSizeScale < 1f)
        val supSpans = parseInlineRichSpans("x<sup>2</sup>")
        val sup = supSpans.first { it.text == "2" }
        assertEquals(1, sup.style.baseline)

        val ruby = parseInlineRichSpans("<ruby>汉<rt>hàn</rt></ruby>").single()
        assertEquals("汉", ruby.text)
        assertEquals("hàn", ruby.rubyText)

        val link = parseInlineRichSpans("<a href=\"https://example.com/doc\">链接</a>").single()
        assertEquals("链接", link.text)
        assertEquals("https://example.com/doc", link.style.href)
        assertTrue(link.style.underline)

        val img = parseInlineRichSpans("<img src=\"/card-assets/a.png\" alt=\"图\">").single()
        assertEquals("图", img.text)
        assertEquals("/card-assets/a.png", img.style.imageSrc)

        val brText = parseInlineRichSpans("第一行<br>第二行").joinToString("") { it.text }
        assertEquals("第一行\n第二行", brText)

        val qText = parseInlineRichSpans("<q>引用</q>").joinToString("") { it.text }
        assertEquals("“引用”", qText)
    }

    @Test
    fun `mixed prose and local style rich html split in order`() {
        val raw = """
            前段正文。
            <style>.hp{color:red}</style>
            <div class="hp">HP: 100</div>
            后段正文。
        """.trimIndent()
        val extracted = extractHtmlCardBlocks(raw)
        assertEquals(1, extracted.htmlBlocks.size)
        val html = extracted.htmlBlocks.single()
        assertTrue(html.contains("<style>"))
        assertTrue(html.contains("<div class=\"hp\">"))
        assertTrue(extracted.visibleMarkdown.contains("前段正文。"))
        assertTrue(extracted.visibleMarkdown.contains("后段正文。"))
        assertFalse(extracted.visibleMarkdown.contains("<style"))
        assertFalse(extracted.visibleMarkdown.contains("<div"))
        assertEquals(3, extracted.segments.size)
        assertTrue(extracted.segments[0] is MixedContentSegment.Markdown)
        assertTrue(extracted.segments[1] is MixedContentSegment.Html)
        assertTrue(extracted.segments[2] is MixedContentSegment.Markdown)

        val multiple = extractHtmlCardBlocks("A\n<style>.a{}</style>\n中间\n<div class=\"b\">B</div>\nC")
        assertEquals(2, multiple.htmlBlocks.size)
        val kinds = multiple.segments.map { if (it is MixedContentSegment.Html) "H" else "M" }
        assertEquals(listOf("M", "H", "M", "H", "M"), kinds)
        assertTrue(multiple.visibleMarkdown.contains("中间"))
        assertFalse(multiple.visibleMarkdown.contains("<div"))
    }

    @Test
    fun `inline html and details stay in markdown instead of being swallowed as cards`() {
        val inline = "正文 <b>加粗</b> 与 <span style=\"color:red\">红</span>"
        val extracted = extractHtmlCardBlocks(inline)
        assertTrue(extracted.htmlBlocks.isEmpty())
        assertEquals(inline, extracted.visibleMarkdown)
        assertFalse(containsCommunityHtmlCard(inline))

        val details = "前言\n<details><summary>状态</summary>内容</details>\n后记"
        val extractedDetails = extractHtmlCardBlocks(details)
        assertTrue(extractedDetails.htmlBlocks.isEmpty())
        assertTrue(extractedDetails.visibleMarkdown.contains("<details>"))
        assertFalse(containsCommunityHtmlCard(details))

        val inlineCode = "用 `<div>示例</div>` 标签"
        assertTrue(extractHtmlCardBlocks(inlineCode).htmlBlocks.isEmpty())
        assertTrue(containsCommunityHtmlCard("<style>.a{}</style><div class=\"a\">x</div>"))
    }

    @Test
    fun `streaming unclosed html fence collapses into pending placeholder`() {
        val partial = "开场白\n```html\n<div class=\"x\">\n<span>生成中"
        val state = extractStreamingRenderState(partial)
        assertEquals(StreamingPendingKind.HTML_FENCE, state.pendingKind)
        assertTrue(state.hasPendingHtml)
        assertEquals("前端界面生成中…", state.pendingLabel)
        assertEquals(STREAMING_HTML_PENDING_LABEL, state.pendingLabel)
        assertTrue(state.pendingSource.orEmpty().contains("<div class=\"x\">"))
        assertEquals("开场白", state.visibleMarkdown)
        assertTrue(state.htmlBlocks.isEmpty())
        assertFalse(state.visibleMarkdown.contains("```"))
        assertFalse(state.visibleMarkdown.contains("<div"))

        val same = extractStreamingRenderState(partial)
        assertEquals(state.fingerprint, same.fingerprint)
        assertTrue(extractStreamingRenderState(partial + "x").fingerprint != state.fingerprint)
    }

    @Test
    fun `streaming unclosed details and rich html blocks become pending placeholders`() {
        val details = extractStreamingRenderState("前言\n<details><summary>隐藏</summary>内容尚未结束")
        assertEquals(StreamingPendingKind.DETAILS, details.pendingKind)
        assertTrue(details.pendingSource.orEmpty().contains("<details>"))
        assertEquals("前言", details.visibleMarkdown)
        assertTrue(details.htmlBlocks.isEmpty())

        val rich = extractStreamingRenderState("正文<div style=\"color:red\">半截")
        assertEquals(StreamingPendingKind.RICH_HTML, rich.pendingKind)
        assertEquals("正文", rich.visibleMarkdown)
        assertTrue(rich.pendingSource.orEmpty().contains("<div"))
        assertTrue(rich.hasPendingHtml)

        val stylePending = extractStreamingRenderState("正文<style>.a{color:red}")
        assertEquals(StreamingPendingKind.RICH_HTML, stylePending.pendingKind)
        assertTrue(stylePending.pendingSource.orEmpty().contains("<style>"))

        val partialTag = extractStreamingRenderState("正文<details")
        assertEquals(StreamingPendingKind.DETAILS, partialTag.pendingKind)
        assertTrue(partialTag.hasPendingHtml)
    }

    @Test
    fun `streaming closed fence and closed details are renderable`() {
        val closedFence = extractStreamingRenderState("前\n```html\n<div>OK</div>\n```\n后")
        assertEquals(null, closedFence.pendingKind)
        assertFalse(closedFence.hasPendingHtml)
        assertEquals(listOf("<div>OK</div>"), closedFence.htmlBlocks)
        assertTrue(closedFence.visibleMarkdown.contains("前"))
        assertTrue(closedFence.visibleMarkdown.contains("后"))
        assertFalse(closedFence.visibleMarkdown.contains("```"))
        assertEquals(3, closedFence.segments.size)

        val closedDetails = extractStreamingRenderState("<details><summary>S</summary>body</details>")
        assertFalse(closedDetails.hasPendingHtml)
        assertTrue(closedDetails.htmlBlocks.isEmpty())
        assertTrue(closedDetails.visibleMarkdown.contains("<details>"))

        val closingFence = extractStreamingRenderState(
            "前\n```html\n<div>A</div>\n```\n中间\n```html\n<div>B",
        )
        assertEquals(StreamingPendingKind.HTML_FENCE, closingFence.pendingKind)
        assertEquals(listOf("<div>A</div>"), closingFence.htmlBlocks)
        assertTrue(closingFence.visibleMarkdown.contains("中间"))
        assertTrue(closingFence.pendingSource.orEmpty().contains("<div>B"))
    }

    @Test
    fun `malformed and unclosed tags terminate without leaking raw tags`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val spans = parseInlineRichSpans("<b>没有闭合 <i>斜体")
            val text = spans.joinToString("") { it.text }
            assertFalse(text.contains("<b>"))
            assertFalse(text.contains("<i>"))
            assertTrue(text.contains("没有闭合"))
            assertTrue(spans.any { it.style.bold })
            assertTrue(spans.any { it.style.italic })

            val partialInline = parseInlineRichSpans("正文<b").joinToString("") { it.text }
            assertEquals("正文", partialInline)

            val huge = parseInlineRichSpans("<div>".repeat(5000) + "<span>尾部")
            assertTrue(huge.isNotEmpty())
            assertFalse(huge.joinToString("") { it.text }.contains("<div>"))

            val malformedRich = extractHtmlCardBlocks("<div><span>".repeat(2000) + "尾巴")
            assertNotNull(malformedRich)

            val malformedStream = extractStreamingRenderState("<details>" + "<div>".repeat(3000) + "<style>" + "x".repeat(50000))
            assertTrue(malformedStream.hasPendingHtml)
            assertTrue(malformedStream.pendingSource.orEmpty().isNotEmpty())
        }
    }
}
