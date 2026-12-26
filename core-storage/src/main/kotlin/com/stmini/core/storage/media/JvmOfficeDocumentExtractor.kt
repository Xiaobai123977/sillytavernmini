package com.stmini.core.storage.media

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Node

class JvmOfficeDocumentExtractor : DocumentExtractorPort {
    companion object {
        const val SAMPLE_MAX_BYTES = 64 * 1024 * 1024
        const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 128 * 1024 * 1024
        private const val MAX_ODF_ROWS = 20000
        private const val MAX_ODF_ROW_CELLS = 2048
        private const val MAX_ODF_COL_REPEAT = 1024
        private val binaryFileExts = ("zip apk aab rar 7z tar gz bz2 xz zst jar war pdf doc docx xls xlsx ppt pptx odt ods odp rtf pages numbers key epub mobi azw3 chm ps psd ai eps fig sketch xd ttf otf woff woff2 eot class dex so dll exe msi dmg iso bin dat db sqlite sqlite3 realm wallet png jpg jpeg webp gif bmp heic heif avif tiff tif ico raw cr2 nef mp3 flac wav ogg oga m4a aac opus wma aiff mp4 mkv webm mov avi 3gp 3g2 ts m4v wmv mpg mpeg flv rmvb").split(' ').toSet()
    }
    override suspend fun extract(source: BoundedByteSource, fileName: String, maxChars: Int): DomainResult<ExtractedDocumentSample> {
        require(maxChars >= 0)
        try {
            val bytes = source.readUpTo(SAMPLE_MAX_BYTES.toLong()) ?: return err("document_too_large", "Document exceeds 64 MiB")
            if (bytes.isEmpty()) return err("document_unsupported", "Document is empty")
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val extracted = when (ext) {
                "docx", "xlsx", "pptx", "epub", "odt", "ods", "odp" -> extractPackage(bytes, ext, maxChars)
                else -> {
                    if (ext in binaryFileExts || looksBinary(bytes)) return err("document_unsupported", "File is binary or unsupported")
                    decode(bytes).takeIf { it.isNotBlank() } ?: return err("document_unsupported", "No readable text found")
                }
            }
            if (extracted.isBlank()) return err("document_unsupported", "No readable text found")
            return DomainResult.Ok(sample(extracted, maxChars, ext))
        } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { return err("document_unsafe_or_invalid", failure.message ?: "Document is invalid") }
    }
    private fun extractPackage(bytes: ByteArray, ext: String, maxChars: Int): String {
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entries.size >= 8192) throw IllegalArgumentException("Too many ZIP entries")
                if (entry.isDirectory) { zip.closeEntry(); continue }
                val path = normalizeEntryPath(entry.name)
                require(!entries.containsKey(path)) { "Duplicate ZIP entry" }
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var count = 0L
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    count += n; total += n
                    if (count > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) throw IllegalArgumentException("Expanded document exceeds safe limits")
                    out.write(buffer, 0, n)
                }
                entries[path] = out.toByteArray()
                zip.closeEntry()
            }
        }
        if (ext != "epub" && "META-INF/encryption.xml" in entries) throw IllegalArgumentException("Encrypted package")
        return when (ext) {
            "docx" -> paragraphs(xml(required(entries,"word/document.xml")))
            "pptx" -> presentation(entries, maxChars)
            "xlsx" -> workbook(entries, maxChars)
            "odt" -> openDocumentText(entries)
            "ods" -> openDocumentSpreadsheet(entries, maxChars)
            "odp" -> openDocumentPresentation(entries)
            else -> book(entries)
        }.trim()
    }
    private fun required(entries: Map<String,ByteArray>, name: String) = entries[name] ?: throw IllegalArgumentException("Missing $name")
    private fun xml(bytes: ByteArray): org.w3c.dom.Document {
        val f = DocumentBuilderFactory.newInstance()
        f.setFeature("http://xml.org/sax/features/external-general-entities", false)
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        f.isXIncludeAware = false; f.isExpandEntityReferences = false
        return f.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }
    private fun descendants(node: Node, local: String): List<Node> {
        val found = ArrayList<Node>()
        fun visit(n: Node) { if (n.nodeType == Node.ELEMENT_NODE && (n.localName ?: n.nodeName.substringAfter(':')) == local) found += n; val children = n.childNodes; for (i in 0 until children.length) visit(children.item(i)) }
        visit(node); return found
    }
    private fun inner(node: Node): String { val b = StringBuilder(); fun visit(n: Node) { if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) b.append(n.nodeValue); else { val c=n.childNodes; for(i in 0 until c.length) visit(c.item(i)) } }; visit(node); return b.toString() }
    private fun paragraphs(doc: org.w3c.dom.Document): String {
        val ps = descendants(doc,"p")
        fun runs(n: Node) = descendants(n,"t").joinToString("") { inner(it) }
        return if (ps.isEmpty()) runs(doc) else ps.joinToString("\n") { runs(it) }
    }
    private fun numbered(keys: Set<String>, prefix: String): List<String> = keys.mapNotNull { key -> if (!key.startsWith(prefix) || !key.endsWith(".xml")) null else key.removePrefix(prefix).removeSuffix(".xml").toIntOrNull()?.let { it to key } }.sortedBy { it.first }.map { it.second }
    private fun presentation(entries: Map<String, ByteArray>, maxChars: Int): String {
        val out = StringBuilder()
        for (slide in numbered(entries.keys, "ppt/slides/slide")) {
            val body = paragraphs(xml(required(entries, slide))).trim()
            val parts = ArrayList<String>()
            if (body.isNotEmpty()) parts += body
            for (notePath in slideNotesPaths(entries, slide)) {
                val noteText = presentationNotesParagraphs(xml(required(entries, notePath))).trim()
                if (noteText.isNotEmpty()) parts += "[Speaker notes]\n$noteText"
            }
            if (parts.isNotEmpty()) {
                if (out.isNotEmpty()) out.append("\n\n")
                out.append(parts.joinToString("\n"))
                if (out.length >= maxChars) return out.toString()
            }
        }
        return out.toString()
    }
    private fun slideNotesPaths(entries: Map<String, ByteArray>, slidePath: String): List<String> {
        val found = LinkedHashSet<String>()
        val fileName = slidePath.substringAfterLast('/')
        val relsPath = "ppt/slides/_rels/$fileName.rels"
        entries[relsPath]?.let { relsBytes ->
            runCatching {
                for (rel in descendants(xml(relsBytes), "Relationship")) {
                    val type = rel.attributes?.getNamedItem("Type")?.nodeValue.orEmpty()
                    if (!type.endsWith("/notesSlide")) continue
                    val target = rel.attributes?.getNamedItem("Target")?.nodeValue.orEmpty()
                    val resolved = resolvePackagePart("ppt/slides", target) ?: continue
                    if (resolved in entries) found += resolved
                }
            }
        }
        if (found.isEmpty()) {
            val fallback = slidePath.replace("ppt/slides/slide", "ppt/notesSlides/notesSlide")
            if (fallback in entries) found += fallback
        }
        return found.toList()
    }
    private fun resolvePackagePart(baseDir: String, target: String): String? {
        val clean = target.substringBefore('#').replace('\\', '/')
        if (clean.isEmpty() || '\\' in target) return null
        val combined = if (clean.startsWith('/')) clean.removePrefix("/") else "$baseDir/$clean"
        val stack = ArrayList<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> { if (stack.isEmpty()) return null; stack.removeAt(stack.lastIndex) }
                else -> stack += part
            }
        }
        return stack.joinToString("/")
    }
    private fun presentationNotesParagraphs(doc: org.w3c.dom.Document): String {
        val paragraphs = descendants(doc, "p").map { p ->
            descendants(p, "t").joinToString("") { inner(it) }
        }.filter { it.isNotBlank() }
        return paragraphs.joinToString("\n")
    }
    private fun workbook(entries: Map<String,ByteArray>, maxChars: Int): String {
        val strings = entries["xl/sharedStrings.xml"]?.let { descendants(xml(it),"si").map { si ->
            descendants(si, "t").joinToString("") { inner(it) }
        } }.orEmpty()
        val relTargets = LinkedHashMap<String, String>()
        entries["xl/_rels/workbook.xml.rels"]?.let { relsBytes ->
            for (rel in descendants(xml(relsBytes), "Relationship")) {
                val id = rel.attributes?.getNamedItem("Id")?.nodeValue ?: continue
                val target = rel.attributes?.getNamedItem("Target")?.nodeValue ?: continue
                resolvePackagePart("xl", target)?.let { relTargets[id] = it }
            }
        }
        val sheets = ArrayList<Pair<String, String>>()
        entries["xl/workbook.xml"]?.let { wbBytes ->
            for (sheet in descendants(xml(wbBytes), "sheet")) {
                val name = sheet.attributes?.getNamedItem("name")?.nodeValue.orEmpty()
                val relId = sheet.attributes?.getNamedItem("r:id")?.nodeValue
                    ?: sheet.attributes?.getNamedItemNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")?.nodeValue
                val path = relId?.let { relTargets[it] }?.takeIf { it in entries }
                if (path != null) sheets += name.ifBlank { path.substringAfterLast('/').removeSuffix(".xml") } to path
            }
        }
        if (sheets.isEmpty()) {
            for (path in numbered(entries.keys, "xl/worksheets/sheet")) {
                sheets += path.substringAfterLast('/').removeSuffix(".xml") to path
            }
        }
        val out = StringBuilder()
        for ((sheetName, sheetPath) in sheets) {
            val doc = xml(required(entries,sheetPath)); var sheetStarted = false
            for (row in descendants(doc,"row")) {
                val cells = row.childNodes; val values = ArrayList<String>()
                for (i in 0 until cells.length) { val cell=cells.item(i); if ((cell.localName ?: cell.nodeName.substringAfter(':')) != "c") continue
                    val value = descendants(cell,"v").firstOrNull()?.let(::inner).orEmpty()
                    val text = when (cell.attributes?.getNamedItem("t")?.nodeValue) {
                        "s" -> strings.getOrNull(value.toIntOrNull() ?: -1).orEmpty()
                        "inlineStr" -> descendants(cell,"is").firstOrNull()?.let { isNode -> descendants(isNode,"t").joinToString("") { inner(it) } }.orEmpty()
                        "b" -> when (value.trim()) { "1" -> "TRUE"; "0" -> "FALSE"; else -> value }
                        else -> value
                    }
                    if (text.isNotEmpty()) values += text
                }
                if (values.isNotEmpty()) { if (!sheetStarted) { out.append("[").append(sheetName).append("]\n"); sheetStarted=true }; out.append(values.joinToString(" | ")).append('\n'); if (out.length >= maxChars) return out.toString() }
            }
        }
        return out.toString()
    }
    private fun odfInlineText(node: Node): String {
        val b = StringBuilder()
        fun visit(n: Node) {
            if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) {
                b.append(n.nodeValue)
                return
            }
            if (n.nodeType != Node.ELEMENT_NODE) {
                val ch = n.childNodes
                for (i in 0 until ch.length) visit(ch.item(i))
                return
            }
            val local = n.localName ?: n.nodeName.substringAfter(':')
            when (local) {
                "s" -> {
                    val c = n.attributes?.getNamedItem("text:c")?.nodeValue?.toIntOrNull()?.coerceIn(1, 1024) ?: 1
                    b.append(" ".repeat(c))
                }
                "tab" -> b.append('\t')
                "line-break" -> b.append('\n')
                else -> {
                    val ch = n.childNodes
                    for (i in 0 until ch.length) visit(ch.item(i))
                }
            }
        }
        visit(node)
        return b.toString()
    }
    private fun odfBodyParagraphs(doc: org.w3c.dom.Document, blockLocals: Set<String>): List<String> =
        descendants(doc, "office-text").let { roots ->
            val source = roots.ifEmpty { listOf(doc) }
            val out = ArrayList<String>()
            for (r in source) {
                for (node in descendants(r)) {
                    val local = node.localName ?: node.nodeName.substringAfter(':')
                    if (local in blockLocals) out += odfInlineText(node).trim()
                }
            }
            out.filter { it.isNotEmpty() }
        }
    private fun descendants(node: Node): List<Node> {
        val found = ArrayList<Node>()
        fun visit(n: Node) { if (n.nodeType == Node.ELEMENT_NODE) found += n; val ch = n.childNodes; for (i in 0 until ch.length) visit(ch.item(i)) }
        visit(node); return found
    }
    private fun openDocumentText(entries: Map<String, ByteArray>): String {
        val doc = xml(required(entries, "content.xml"))
        return odfBodyParagraphs(doc, setOf("h", "p")).joinToString("\n")
    }
    private fun openDocumentSpreadsheet(entries: Map<String, ByteArray>, maxChars: Int): String {
        val doc = xml(required(entries, "content.xml"))
        val out = StringBuilder()
        var tableIndex = 0
        for (table in descendants(doc, "table")) {
            tableIndex++
            val name = table.attributes?.getNamedItem("table:name")?.nodeValue
                ?: table.attributes?.getNamedItem("name")?.nodeValue
                ?: "Sheet$tableIndex"
            val rowsOut = ArrayList<String>()
            var rowBudget = 0
            for (row in descendants(table, "table-row")) {
                if (rowBudget >= MAX_ODF_ROWS) break
                val values = ArrayList<String>()
                var colCount = 0
                val childNodes = row.childNodes
                for (i in 0 until childNodes.length) {
                    val cell = childNodes.item(i)
                    val cellLocal = cell.localName ?: cell.nodeName.substringAfter(':')
                    if (cellLocal != "table-cell" && cellLocal != "covered-table-cell") continue
                    val repeat = (cell.attributes?.getNamedItem("table:number-columns-repeated")?.nodeValue?.toIntOrNull() ?: 1)
                        .coerceIn(1, MAX_ODF_COL_REPEAT)
                    val text = odfCellText(cell)
                    for (r in 0 until repeat) {
                        if (colCount >= MAX_ODF_ROW_CELLS) break
                        colCount++
                        if (text.isNotEmpty()) values += text
                    }
                }
                rowBudget++
                if (values.isNotEmpty()) rowsOut += values.joinToString(" | ")
            }
            if (rowsOut.isNotEmpty()) {
                out.append('[').append(name).append("]\n")
                out.append(rowsOut.joinToString("\n")).append('\n')
                if (out.length >= maxChars) return out.toString()
            }
        }
        return out.toString()
    }
    private fun odfCellText(cell: Node): String {
        val officeValue = cell.attributes?.getNamedItem("office:value")?.nodeValue
        if (!officeValue.isNullOrBlank()) return officeValue
        val ps = descendants(cell, "p")
        return ps.joinToString(" ") { odfInlineText(it).trim() }.trim()
    }
    private fun openDocumentPresentation(entries: Map<String, ByteArray>): String {
        val doc = xml(required(entries, "content.xml"))
        val slides = ArrayList<String>()
        for (page in descendants(doc, "page")) {
            val paras = ArrayList<String>()
            for (node in descendants(page)) {
                val local = node.localName ?: node.nodeName.substringAfter(':')
                if (local == "p" || local == "h") paras += odfInlineText(node).trim()
            }
            val nonBlank = paras.filter { it.isNotEmpty() }
            if (nonBlank.isNotEmpty()) slides += nonBlank.joinToString("\n")
        }
        return slides.joinToString("\n\n")
    }
    private fun book(entries: Map<String,ByteArray>): String {
        val container = xml(required(entries,"META-INF/container.xml"))
        val rootfile = descendants(container,"rootfile").firstOrNull() ?: throw IllegalArgumentException("Missing EPUB rootfile")
        val packagePath = rootfile.attributes.getNamedItem("full-path")?.nodeValue ?: throw IllegalArgumentException("Missing EPUB root path")
        validatePath(packagePath)
        val pkg = xml(required(entries,packagePath))
        val manifest = descendants(pkg,"item").associate { (it.attributes.getNamedItem("id")?.nodeValue ?: "") to (it.attributes.getNamedItem("href")?.nodeValue ?: throw IllegalArgumentException("Missing href")) }
        val output = ArrayList<String>(); val seen = HashSet<String>()
        for (ref in descendants(pkg,"itemref")) {
            val idref=ref.attributes.getNamedItem("idref")?.nodeValue ?: continue
            val href=manifest[idref] ?: throw IllegalArgumentException("Missing EPUB manifest item")
            val decoded=URLDecoder.decode(href.substringBefore('#').replace("+","%2B"),"UTF-8")
            validatePath(decoded)
            val resolved = normalizeRelative(packagePath.substringBeforeLast('/', ""),decoded)
            if (!seen.add(resolved)) continue
            val body=descendants(xml(required(entries,resolved)),"body").firstOrNull() ?: continue
            output += textWithoutScriptStyle(body)
        }
        return output.joinToString("\n\n")
    }
    private fun validatePath(path: String) {
        require(path.isNotEmpty() && !path.startsWith('/') && !path.startsWith('\\') && '\\' !in path) { "Unsafe EPUB path" }
        val parts=path.split('/'); require(parts.none { it.isEmpty() }) { "Unsafe EPUB path" }
        val stack=ArrayList<String>(); for (part in parts) { when(part) { "." -> Unit; ".." -> { require(stack.isNotEmpty()) { "EPUB path traversal" }; stack.removeAt(stack.lastIndex) }; else -> stack += part } }
        require(stack.isNotEmpty()) { "Unsafe EPUB path" }
    }
    private fun normalizeRelative(base: String, path: String): String { val stack=ArrayList<String>(); (if(base.isEmpty()) emptyList() else base.split('/')).forEach { stack += it }; path.split('/').forEach { when(it) { "." -> Unit; ".." -> { require(stack.isNotEmpty()); stack.removeAt(stack.lastIndex) }; else -> stack += it } }; require(stack.isNotEmpty()); return stack.joinToString("/") }
    private fun textWithoutScriptStyle(root: Node): String { val out=ArrayList<String>(); fun visit(n:Node,blocked:Boolean=false) { val name=n.localName ?: n.nodeName.substringAfter(':'); val skip=blocked || name.equals("script",true) || name.equals("style",true); if (!skip && (n.nodeType==Node.TEXT_NODE || n.nodeType==Node.CDATA_SECTION_NODE)) n.nodeValue.trim().takeIf { it.isNotEmpty() }?.let(out::add); val c=n.childNodes; for(i in 0 until c.length) visit(c.item(i),skip) }; visit(root); return out.joinToString(" ") }
    private fun normalizeEntryPath(raw: String): String {
        val slash = raw.replace('\\', '/')
        require(!slash.startsWith('/') && !Regex("^[A-Za-z]:").containsMatchIn(slash)) { "Absolute ZIP entry path" }
        val parts = ArrayList<String>()
        slash.split('/').forEach { part -> when (part) {
            "", "." -> Unit
            ".." -> { require(parts.isNotEmpty()) { "ZIP path traversal" }; parts.removeAt(parts.lastIndex) }
            else -> parts += part
        } }
        require(parts.isNotEmpty()) { "Invalid ZIP entry path" }
        return parts.joinToString("/")
    }
    private fun looksBinary(bytes: ByteArray): Boolean {
        if (bytes.size >= 2 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) || (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))) return false
        val probe=bytes.take(8192); if(probe.isEmpty()) return false; val controls=probe.count { val x=it.toInt() and 255; x<9 || x in 14..31 }; return controls.toDouble()/probe.size > .02
    }
    private fun decode(bytes: ByteArray): String = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        else -> try { StandardCharsets.UTF_8.newDecoder().decode(ByteBufferWrap.wrap(bytes)).toString() } catch (_: Exception) { String(bytes,StandardCharsets.ISO_8859_1) }
    }
    private fun sample(text: String, maxChars: Int, format: String): ExtractedDocumentSample {
        if(text.length<=maxChars) return ExtractedDocumentSample(text,text.length,0,format)
        fun marker(omitted: Int) = "\n[... $omitted characters omitted ...]\n"
        var marker = marker(text.length)
        while (marker.length <= maxChars) {
            val available = maxChars - marker.length
            val head = (available * .7).toInt()
            val tail = available - head
            val nextOmitted = text.length - available
            val nextMarker = marker(nextOmitted)
            if (nextMarker.length == marker.length) {
                val result = text.substring(0, head) + nextMarker + text.substring(text.length - tail)
                return ExtractedDocumentSample(result, result.length, nextOmitted, format)
            }
            marker = nextMarker
        }
        val result = text.take(maxChars)
        val omitted = text.length - result.length
        return ExtractedDocumentSample(result, result.length, omitted, format)
    }
    private fun err(code:String,message:String):DomainResult.Err = DomainResult.Err(DomainError.Validation(code,message))
}

private object ByteBufferWrap { fun wrap(bytes: ByteArray) = java.nio.ByteBuffer.wrap(bytes) }
