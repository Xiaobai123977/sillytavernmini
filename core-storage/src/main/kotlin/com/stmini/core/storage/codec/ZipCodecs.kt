package com.stmini.core.storage.codec

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

    fun isZip(bytes: ByteArray): Boolean {
        for (index in 0..bytes.size - 4) if (bytes[index] == 0x50.toByte() && bytes[index + 1] == 0x4b.toByte() && (bytes[index + 2] == 3.toByte() || bytes[index + 2] == 5.toByte() || bytes[index + 2] == 7.toByte())) return true
        return false
    }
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
        val archive = zipStart(bytes)
        val central = inspectCentralDirectory(archive)
        val result = mutableListOf<ZipItem>()
        val paths = mutableSetOf<String>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(archive)).use { input ->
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

    private fun zipStart(bytes: ByteArray): ByteArray {
        if (bytes.size < 4 || (bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte() && bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte())) return bytes
        for (index in 1..bytes.size - 4) {
            if (bytes[index] == 0x50.toByte() && bytes[index + 1] == 0x4b.toByte() && bytes[index + 2] == 0x03.toByte() && bytes[index + 3] == 0x04.toByte()) {
                return bytes.copyOfRange(index, bytes.size)
            }
        }
        return bytes
    }

    private fun inspectCentralDirectory(bytes: ByteArray): Set<String> {
        val paths = linkedSetOf<String>()
        var position = 0
        while (position <= bytes.size - 46) {
            if (u32(bytes, position) != 0x02014b50L) { position++; continue }
            val nameLength = u16(bytes, position + 28)
            val extraLength = u16(bytes, position + 30)
            val commentLength = u16(bytes, position + 32)
            val end = position + 46 + nameLength + extraLength + commentLength
            if (end > bytes.size) throw SecurityException("truncated ZIP central directory")
            val name = bytes.copyOfRange(position + 46, position + 46 + nameLength).toString(Charsets.UTF_8)
            val normalized = normalize(name)
            if (!paths.add(normalized)) throw SecurityException("duplicate ZIP central path")
            val externalAttributes = u32(bytes, position + 38)
            if (((externalAttributes ushr 16) and 0xF000L) == 0xA000L) throw SecurityException("ZIP symlink")
            if (paths.size > MAX_ENTRIES) throw SecurityException("too many ZIP entries")
            position = end
        }
        return paths
    }

    private fun u16(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
    private fun u32(bytes: ByteArray, offset: Int): Long = u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)

    fun write(items: List<ZipItem>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (item in items) {
                val entry = ZipEntry(item.path)
                entry.method = ZipEntry.DEFLATED
                zip.putNextEntry(entry)
                zip.write(item.bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun InputStream.readBytesLimited(limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            if (out.size().toLong() + count > limit) throw SecurityException("ZIP uncompressed size")
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}

class CharxCardCodec : CardCodec {
    override fun decode(bytes: ByteArray, fileName: String?): DomainResult<DecodedCard> = try {
        val entries = ZipSupport.read(findZipStart(bytes))
        val byPath = entries.associateBy { it.path }
        val cardEntry = byPath["card.json"] ?: return validationError("missing_card_json")
        val raw = cardEntry.bytes.copyOf()
        val document = RawJsonDocument.fromJsonString(raw.toString(StandardCharsets.UTF_8))
        val root = document.root as? JsonObject ?: return validationError("invalid_card", "card.json must be an object")
        val validation = CardValidator.validate(document)
        val detected = validation.version ?: specVersion(root)
        if (detected == null) return validationError("invalid_card", validation.error ?: "invalid card")

        val warnings = mutableListOf<com.stmini.core.model.ImportWarning>()
        val assets = collectAssets(root, byPath, warnings)
        val icon = assets.filter { it.type == "icon" && IMAGE_EXTENSIONS.contains(it.ext) }
            .firstOrNull { it.name.equals("main", ignoreCase = true) }
            ?: assets.firstOrNull { it.type == "icon" && IMAGE_EXTENSIONS.contains(it.ext) }
        DomainResult.Ok(
            DecodedCard(
                document,
                raw,
                CardContainerFormat.CHARX,
                detected,
                fileName,
                warnings,
                bytes.copyOf(),
                resolvedAssets = assets,
                mainAssetPath = icon?.zipPath,
            ),
        )
    } catch (e: SecurityException) {
        validationError("invalid_zip_security", e.message ?: "invalid ZIP")
    } catch (e: Exception) {
        validationError("invalid_charx", e.message ?: "invalid CharX")
    }

    override fun encode(card: DecodedCard, options: CardEncodeOptions): DomainResult<ByteArray> = try {
        val original = card.originalContainer ?: return validationError("charx_container_missing")
        val originalArchive = findZipStart(original)
        val entries = ZipSupport.read(originalArchive).map { if (it.path == "card.json") it.copy(bytes = jsonBytes(card)) else it }
        DomainResult.Ok(ZipSupport.write(entries))
    } catch (e: SecurityException) {
        validationError("invalid_zip_security", e.message ?: "invalid ZIP")
    } catch (e: Exception) {
        validationError("invalid_charx", e.message ?: "invalid CharX")
    }

    private fun collectAssets(
        root: JsonObject,
        entries: Map<String, ZipItem>,
        warnings: MutableList<com.stmini.core.model.ImportWarning>,
    ): List<DecodedAsset> {
        val data = root["data"] as? JsonObject ?: return emptyList()
        val listed = data["assets"] as? JsonArray ?: return emptyList()
        return listed.mapIndexedNotNull { index, element ->
            val asset = element as? JsonObject ?: return@mapIndexedNotNull null
            val uri = (asset["uri"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val path = embeddedPath(uri)
            if (path == null) {
                warnings += com.stmini.core.model.ImportWarning("unresolved_asset", uri.ifEmpty { null }, "CharX asset URI is not embedded")
                return@mapIndexedNotNull null
            }
            if (entries[path] == null) {
                warnings += com.stmini.core.model.ImportWarning("missing_asset", path, "CharX asset entry is missing")
                return@mapIndexedNotNull null
            }
            val extFromMetadata = (asset["ext"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim().removePrefix(".").lowercase()
            val ext = extFromMetadata.ifEmpty { path.substringAfterLast('.', "").lowercase() }
            DecodedAsset(
                type = (asset["type"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase(),
                name = (asset["name"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                ext = ext,
                zipPath = path,
                order = index,
            )
        }
    }

    private fun embeddedPath(uri: String): String? {
        if (uri.isBlank()) return null
        val lower = uri.lowercase()
        val prefix = EMBEDDED_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return null
        val rawPath = uri.substring(prefix.length)
        return ZipSupport.normalize(rawPath)
    }

    private fun findZipStart(bytes: ByteArray): ByteArray {
        if (bytes.size < 4 || (bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte() && bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte())) return bytes
        for (index in 1..bytes.size - 4) {
            if (bytes[index] == 0x50.toByte() && bytes[index + 1] == 0x4b.toByte() && bytes[index + 2] == 0x03.toByte() && bytes[index + 3] == 0x04.toByte()) {
                return bytes.copyOfRange(index, bytes.size)
            }
        }
        return bytes
    }

    companion object {
        private val EMBEDDED_PREFIXES = listOf("embeded://", "embedded://", "__asset:")
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "apng", "avif", "bmp", "jfif")
    }
}
