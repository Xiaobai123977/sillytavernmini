package com.stmini.core.storage.media

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class JvmOfficeDocumentExtractorTest {
    private fun zip(vararg entries:Pair<String,String>):ByteArray { val out=ByteArrayOutputStream();ZipOutputStream(out).use { z->entries.forEach { (name,text)->z.putNextEntry(ZipEntry(name));z.write(text.toByteArray());z.closeEntry() } };return out.toByteArray() }
    private fun extract(name:String,bytes:ByteArray,max:Int=24000)=runBlocking { JvmOfficeDocumentExtractor().extract(ByteArraySource.of(bytes),name,max) }
    @Test fun extractsDocxXlsxPptxAndEpub() {
        val docx=zip("word/document.xml" to "<document><p><r><t>Alpha</t></r></p><p><r><t>Beta</t></r></p></document>")
        assertTrue((extract("a.docx",docx) as DomainResult.Ok).value.text.contains("Alpha\nBeta"))
        val xlsx=zip("xl/sharedStrings.xml" to "<sst><si><t>Shared</t></si></sst>","xl/worksheets/sheet2.xml" to "<worksheet><row><c t=\"s\"><v>0</v></c></row></worksheet>")
        assertTrue((extract("a.xlsx",xlsx) as DomainResult.Ok).value.text.contains("Shared"))
        val pptx=zip("ppt/slides/slide1.xml" to "<s><p><r><t>Slide</t></r></p></s>")
        assertTrue((extract("a.pptx",pptx) as DomainResult.Ok).value.text.contains("Slide"))
        val epub=zip("META-INF/container.xml" to "<container><rootfile full-path=\"OEBPS/book.opf\"/></container>","OEBPS/book.opf" to "<package><manifest><item id=\"c\" href=\"c.xhtml\"/></manifest><spine><itemref idref=\"c\"/></spine></package>","OEBPS/c.xhtml" to "<html><body><p>Book <b>Text</b></p><script>evil()</script><style>bad</style></body></html>")
        val text=(extract("a.epub",epub) as DomainResult.Ok).value.text;assertTrue(text.contains("Book Text"));assertFalse(text.contains("evil"));assertFalse(text.contains("bad"))
    }
    @Test fun boundedInputZipLimitsEncryptionAndXmlEntitiesAreRejected() {
        val formerlyOversized=ByteArray(2*1024*1024+1) { 65 }
        assertTrue(extract("a.txt",formerlyOversized) is DomainResult.Ok)
        val bomb=zip("word/document.xml" to "<d><p><t>${"x".repeat(33*1024*1024)}</t></p></d>")
        assertTrue(extract("a.docx",bomb) is DomainResult.Err)
        val totalBomb=zip("a.xml" to "x".repeat(8*1024*1024),"b.xml" to "y".repeat(8*1024*1024+1),"word/document.xml" to "<d/>")
        assertTrue(extract("a.docx",totalBomb) is DomainResult.Err)
        val duplicate=zip("word/document.xml" to "<d/>","word/documenx.xml" to "<d/>")
        val unique="word/documenx.xml".toByteArray(); for(i in 0..duplicate.size-unique.size) if(duplicate.copyOfRange(i,i+unique.size).contentEquals(unique)) duplicate[i+"word/documen".length]='t'.code.toByte()
        assertTrue(extract("a.docx",duplicate) is DomainResult.Err)
        val encrypted=zip("word/document.xml" to "<d/>"); val marker=byteArrayOf(0x50,0x4b,1,2).asList().toByteArray(); val pos=encrypted.indices.firstOrNull { i-> i+3<encrypted.size && encrypted.copyOfRange(i,i+4).contentEquals(marker) }!!;encrypted[pos+8]=(encrypted[pos+8].toInt() or 1).toByte()
        assertTrue(extract("a.docx",encrypted) is DomainResult.Err)
        assertTrue(extract("a.docx",zip("META-INF/encryption.xml" to "<encryption/>","word/document.xml" to "<d/>")) is DomainResult.Err)
        assertTrue(extract("a.docx",zip("word/document.xml" to "<!DOCTYPE d [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><d>&x;</d>")) is DomainResult.Err)
    }
    @Test fun epubTraversalAndTextSamplingAndBinaryProbe() {
        fun book(href:String)=zip("META-INF/container.xml" to "<container><rootfile full-path=\"OEBPS/book.opf\"/></container>","OEBPS/book.opf" to "<package><manifest><item id=\"c\" href=\"$href\"/></manifest><spine><itemref idref=\"c\"/></spine></package>","OEBPS/c.xhtml" to "<html><body>ok</body></html>")
        for(href in listOf("../secret.xhtml","/abs.xhtml","..%2Fsecret.xhtml","%5Cevil.xhtml")) assertTrue(extract("a.epub",book(href)) is DomainResult.Err,href)
        val source="a".repeat(100)+"b".repeat(100)
        val sample=(extract("a.txt",source.toByteArray(),100) as DomainResult.Ok).value
        val markerLength="\n[... ${sample.omittedChars} characters omitted ...]\n".length
        val available=100-markerLength
        val head=(available*.7).toInt();val tail=available-head
        assertTrue(sample.text.length<=100)
        assertEquals(sample.text.length,sample.usedChars)
        assertEquals(source.length-head-tail,sample.omittedChars)
        assertTrue(sample.text.startsWith("a".repeat(head)))
        assertTrue(sample.text.endsWith("b".repeat(tail)))
        assertTrue(sample.text.contains("[... ${sample.omittedChars} characters omitted ...]"))

        val tiny=(extract("a.txt",source.toByteArray(),5) as DomainResult.Ok).value
        assertTrue(tiny.text.length<=5)
        assertEquals(tiny.text.length,tiny.usedChars)
        assertEquals(source.length-tiny.text.length,tiny.omittedChars)
        assertEquals(source.take(5),tiny.text)
        assertTrue(extract("x.exe",byteArrayOf(1,2,3)) is DomainResult.Err)
        assertTrue(extract("x.unknown",ByteArray(100) { 0 }) is DomainResult.Err)
    }
    @Test fun `epub accepts html doctype and ignores encryption metadata when readable text exists`() {
        val archive = zip(
            "META-INF/container.xml" to "<container><rootfile full-path=\"OEBPS/book.opf\"/></container>",
            "META-INF/encryption.xml" to "<encryption/>",
            "OEBPS/book.opf" to "<!DOCTYPE package><package><manifest><item id=\"c\" href=\"c.xhtml\"/></manifest><spine><itemref idref=\"c\"/></spine></package>",
            "OEBPS/c.xhtml" to "<!DOCTYPE html><html><body>Readable EPUB</body></html>",
        )
        val result = extract("book.epub", archive)
        assertTrue(result is DomainResult.Ok, result.toString())
        assertTrue((result as DomainResult.Ok).value.text.contains("Readable EPUB"))
    }

    @Test fun `UTF16 BOM text remains readable`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Hello UTF-16".toByteArray(Charsets.UTF_16LE)
        val result = extract("notes.txt", bytes)
        assertTrue(result is DomainResult.Ok, result.toString())
        assertEquals("Hello UTF-16", (result as DomainResult.Ok).value.text)
    }

    @Test fun `xlsx sampling stops once enough output is collected`() {
        val shared="z".repeat(5000)
        val cells=(0 until 9000).joinToString("") { "<c t=\"s\"><v>0</v></c>" }
        val archive=zip("xl/sharedStrings.xml" to "<sst><si><t>$shared</t></si></sst>","xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row>$cells</row></sheetData></worksheet>")
        assertTrue(archive.size < 2*1024*1024)
        val result = extract("huge.xlsx",archive)
        assertTrue(result is DomainResult.Ok)
        assertTrue((result as DomainResult.Ok).value.text.length <= 24000)
    }
}
