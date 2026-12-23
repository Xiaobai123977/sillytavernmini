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
        private val binaryFileExts = ("zip apk aab rar 7z tar gz bz2 xz zst jar war pdf doc docx xls xlsx ppt pptx odt ods odp rtf pages numbers key epub mobi azw3 chm ps psd ai eps fig sketch xd ttf otf woff woff2 eot class dex so dll exe msi dmg iso bin dat db sqlite sqlite3 realm wallet png jpg jpeg webp gif bmp heic heif avif tiff tif ico raw cr2 nef mp3 flac wav ogg oga m4a aac opus wma aiff mp4 mkv webm mov avi 3gp 3g2 ts m4v wmv mpg mpeg flv rmvb").split(' ').toSet()
    }
    override suspend fun extract(source: BoundedByteSource, fileName: String, maxChars: Int): DomainResult<ExtractedDocumentSample> {
        require(maxChars >= 0)
        try {
            val bytes = source.readUpTo(SAMPLE_MAX_BYTES.toLong()) ?: return err("document_too_large", "Document exceeds 64 MiB")
            if (bytes.isEmpty()) return err("document_unsupported", "Document is empty")
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val extracted = when (ext) {
                "docx", "xlsx", "pptx", "epub" -> extractPackage(bytes, ext)
                else -> {
                    if (ext in binaryFileExts || looksBinary(bytes)) return err("document_unsupported", "File is binary or unsupported")
                    decode(bytes).takeIf { it.isNotBlank() } ?: return err("document_unsupported", "No readable text found")
                }
            }
            if (extracted.isBlank()) return err("document_unsupported", "No readable text found")
            return DomainResult.Ok(sample(extracted, maxChars, ext))
        } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { return err("document_unsafe_or_invalid", failure.message ?: "Document is invalid") }
    }
    private fun extractPackage(bytes: ByteArray, ext: String): String {
        rejectEncryptedFlags(bytes)
        val entries = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entries.size >= 2000 || entries.containsKey(entry.name)) throw IllegalArgumentException("Invalid ZIP entry set")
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
                entries[entry.name] = out.toByteArray()
                zip.closeEntry()
            }
        }
        if ("META-INF/encryption.xml" in entries) throw IllegalArgumentException("Encrypted document is not supported")
        return when (ext) {
            "docx" -> paragraphs(xml(required(entries,"word/document.xml")))
            "pptx" -> numbered(entries.keys,"ppt/slides/slide").joinToString("\n\n") { paragraphs(xml(required(entries,it))) }
            "xlsx" -> workbook(entries)
            else -> book(entries)
        }.trim()
    }
    private fun rejectEncryptedFlags(bytes: ByteArray) {
        var i = 0
        while (i + 46 <= bytes.size) {
            if (bytes[i] == 0x50.toByte() && bytes[i+1] == 0x4b.toByte() && bytes[i+2] == 0x01.toByte() && bytes[i+3] == 0x02.toByte()) {
                val flags = (bytes[i+8].toInt() and 255) or ((bytes[i+9].toInt() and 255) shl 8)
                if (flags and 1 != 0) throw IllegalArgumentException("Encrypted ZIP entry")
                val name = (bytes[i+28].toInt() and 255) or ((bytes[i+29].toInt() and 255) shl 8)
                val extra = (bytes[i+30].toInt() and 255) or ((bytes[i+31].toInt() and 255) shl 8)
                val comment = (bytes[i+32].toInt() and 255) or ((bytes[i+33].toInt() and 255) shl 8)
                i += 46 + name + extra + comment
            } else i++
        }
    }
    private fun required(entries: Map<String,ByteArray>, name: String) = entries[name] ?: throw IllegalArgumentException("Missing $name")
    private fun xml(bytes: ByteArray): org.w3c.dom.Document {
        val text = String(bytes, StandardCharsets.UTF_8)
        require(!text.contains("<!ENTITY", true)) { "XML entities are forbidden" }
        val f = DocumentBuilderFactory.newInstance()
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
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
    private fun workbook(entries: Map<String,ByteArray>): String {
        val strings = entries["xl/sharedStrings.xml"]?.let { descendants(xml(it),"si").map(::inner) }.orEmpty()
        val out = StringBuilder()
        for (sheet in numbered(entries.keys,"xl/worksheets/sheet")) {
            val doc = xml(required(entries,sheet)); var sheetStarted = false
            for (row in descendants(doc,"row")) {
                val cells = row.childNodes; val values = ArrayList<String>()
                for (i in 0 until cells.length) { val cell=cells.item(i); if ((cell.localName ?: cell.nodeName.substringAfter(':')) != "c") continue
                    val value = descendants(cell,"v").firstOrNull()?.let(::inner).orEmpty()
                    val text = when (cell.attributes?.getNamedItem("t")?.nodeValue) { "s" -> strings.getOrNull(value.toIntOrNull() ?: -1) ?: ""; "inlineStr" -> descendants(cell,"is").firstOrNull()?.let(::inner).orEmpty(); else -> value }
                    if (text.isNotEmpty()) values += text
                }
                if (values.isNotEmpty()) { if (!sheetStarted) { out.append("[").append(sheet.substringAfterLast('/').removeSuffix(".xml")).append("]\n"); sheetStarted=true }; out.append(values.joinToString(" | ")).append('\n'); if (out.length > MAX_ENTRY_BYTES) throw IllegalArgumentException("Workbook output too large") }
            }
        }
        return out.toString()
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
    private fun looksBinary(bytes: ByteArray): Boolean { val probe=bytes.take(8192); if(probe.isEmpty()) return false; val controls=probe.count { val x=it.toInt() and 255; x<9 || x in 14..31 }; return controls.toDouble()/probe.size > .02 }
    private fun decode(bytes: ByteArray): String = try { StandardCharsets.UTF_8.newDecoder().decode(ByteBufferWrap.wrap(bytes)).toString() } catch (_: Exception) { String(bytes,StandardCharsets.ISO_8859_1) }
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
