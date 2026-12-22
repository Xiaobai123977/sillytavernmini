package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.DomainResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class ZipItem(val path: String, val bytes: ByteArray, val method: Int, val compressedSize: Long)
internal object ZipSupport {
    private const val MAX_ENTRIES = 2048
    private const val MAX_TOTAL = 128L * 1024 * 1024
    private const val MAX_RATIO = 100L
    fun isZip(bytes: ByteArray): Boolean = bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte() && (bytes[2] == 3.toByte() || bytes[2] == 5.toByte() || bytes[2] == 7.toByte())
    fun hasEntry(bytes: ByteArray, wanted: String): Boolean = try { read(bytes).any { it.path == normalize(wanted) } } catch (_: Exception) { false }
    fun normalize(raw: String): String {
        val slash = raw.replace('\\', '/')
        if (slash.startsWith("/") || Regex("^[A-Za-z]:/").containsMatchIn(slash)) throw SecurityException("absolute ZIP path")
        val result = ArrayDeque<String>()
        for (part in slash.split('/')) {
            if (part.isEmpty() || part == ".") continue
            if (part == "..") throw SecurityException("path traversal")
            result.addLast(part)
        }
        if (result.isEmpty()) throw SecurityException("empty ZIP path")
        return result.joinToString("/")
    }
    fun read(bytes: ByteArray): List<ZipItem> {
        val central = inspectCentralDirectory(bytes)
        val result = mutableListOf<ZipItem>(); val paths = mutableSetOf<String>(); var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (result.size >= MAX_ENTRIES) throw SecurityException("too many ZIP entries")
                val path = normalize(entry.name)
                if (!paths.add(path)) throw SecurityException("duplicate ZIP path")
                if (central.isNotEmpty() && path !in central) throw SecurityException("ZIP central/local path mismatch")
                val data = input.readBytesLimited(MAX_TOTAL - total)
                total += data.size
                if (data.size > 1_048_576 && entry.compressedSize > 0 && data.size.toLong() > entry.compressedSize * MAX_RATIO) throw SecurityException("ZIP compression ratio")
                result += ZipItem(path, data, entry.method, entry.compressedSize)
            }
        }
        if (central.size != result.size) throw SecurityException("ZIP central/local entry mismatch")
        return result
    }
    private fun inspectCentralDirectory(bytes: ByteArray): Set<String> {
        val paths = linkedSetOf<String>(); var p = 0
        while (p <= bytes.size - 46) {
            if (u32(bytes, p) != 0x02014b50L) { p++; continue }
            val nameLength = u16(bytes, p + 28); val extraLength = u16(bytes, p + 30); val commentLength = u16(bytes, p + 32)
            val end = p + 46 + nameLength + extraLength + commentLength
            if (end > bytes.size) throw SecurityException("truncated ZIP central directory")
            val name = bytes.copyOfRange(p + 46, p + 46 + nameLength).toString(Charsets.UTF_8)
            val normalized = normalize(name)
            if (!paths.add(normalized)) throw SecurityException("duplicate ZIP central path")
            val externalAttributes = u32(bytes, p + 38)
            if (((externalAttributes ushr 16) and 0xF000L) == 0xA000L) throw SecurityException("ZIP symlink")
            if (paths.size > MAX_ENTRIES) throw SecurityException("too many ZIP entries")
            p = end
        }
        return paths
    }
    private fun u16(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
    private fun u32(bytes: ByteArray, offset: Int): Long = u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)
    fun write(items: List<ZipItem>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip -> for (item in items) { val e = ZipEntry(item.path); e.method = ZipEntry.DEFLATED; zip.putNextEntry(e); zip.write(item.bytes); zip.closeEntry() } }
        return out.toByteArray()
    }
    private fun InputStream.readBytesLimited(limit: Long): ByteArray {
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (true) { val n = read(buf); if (n < 0) break; if (out.size().toLong() + n > limit) throw SecurityException("ZIP uncompressed size"); out.write(buf, 0, n) }
        return out.toByteArray()
    }
}

class CharxCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val entries = ZipSupport.read(bytes); val card = entries.firstOrNull { it.path == "card.json" } ?: return validationError("missing_card_json")
        val raw = card.bytes.copyOf(); val doc = com.stmini.core.model.RawJsonDocument.fromJsonString(raw.toString(StandardCharsets.UTF_8))
        val validation = CardValidator.validate(doc)
        val detected = validation.version ?: specVersion(doc.root)
        if (detected == null) validationError("invalid_card", validation.error ?: "invalid card")
        else DomainResult.Ok(DecodedCard(doc, raw, CardContainerFormat.CHARX, detected, fileName, originalContainer = bytes.copyOf()))
    } catch (e: SecurityException) { validationError("invalid_zip_security", e.message ?: "invalid ZIP") }
      catch (e: Exception) { validationError("invalid_charx", e.message ?: "invalid CharX") }
    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = try {
        val original = card.originalContainer ?: return validationError("charx_container_missing")
        val entries = ZipSupport.read(original).map { if (it.path == "card.json") it.copy(bytes = jsonBytes(card)) else it }
        DomainResult.Ok(ZipSupport.write(entries))
    } catch (e: Exception) { validationError("invalid_charx", e.message ?: "invalid CharX") }
}
