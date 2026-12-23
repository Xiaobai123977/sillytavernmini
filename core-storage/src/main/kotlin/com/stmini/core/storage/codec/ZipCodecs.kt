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
        val result = mutableListOf<ZipItem>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(archive)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (result.size >= MAX_ENTRIES) throw SecurityException("too many ZIP entries")
                val path = normalize(entry.name)
                val data = input.readBytesLimited(MAX_TOTAL - total)
                total += data.size
                result += ZipItem(path, data, entry.method, entry.compressedSize)
            }
        }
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
        val document = parseJsonDocument(raw)
        val root = document.root as? JsonObject ?: return validationError("invalid_card", "card.json must be an object")
        val detected = tolerantSpecVersion(document) ?: return validationError("invalid_card", CardValidator.lastValidationError ?: "invalid card")

        val warnings = mutableListOf<com.stmini.core.model.ImportWarning>()
        val assets = collectAssets(root, byPath, warnings)
        val icon = assets.firstOrNull { it.type == "icon" && IMAGE_EXTENSIONS.contains(it.ext) && it.name.equals("main", ignoreCase = true) }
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
        if (card.rawJsonBytes.isNotEmpty()) {
            return DomainResult.Ok(original.copyOf())
        }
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
            val uri = (asset["uri"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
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
        val normalizedUri = uri.trim()
        val lower = normalizedUri.lowercase()
        val prefix = EMBEDDED_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return null
        val rawPath = normalizedUri.substring(prefix.length)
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
