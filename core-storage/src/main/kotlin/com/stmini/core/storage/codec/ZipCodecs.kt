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

internal data class ZipItem(val path: String, val bytes: ByteArray)

internal object ZipSupport {
    private const val MAX_ENTRIES = 8192
    private const val MAX_TOTAL = 256L * 1024 * 1024

    fun isZip(bytes: ByteArray): Boolean {
        for (index in 0..bytes.size - 4) if (bytes[index] == 0x50.toByte() && bytes[index + 1] == 0x4b.toByte() && (bytes[index + 2] == 3.toByte() || bytes[index + 2] == 5.toByte() || bytes[index + 2] == 7.toByte())) return true
        return false
    }
    fun hasEntry(bytes: ByteArray, wanted: String): Boolean = try {
        val normalized = normalize(wanted)
        ZipInputStream(ByteArrayInputStream(zipStart(bytes))).use { input ->
            while (true) {
                val entry = input.nextEntry ?: return false
                if (!entry.isDirectory && runCatching { normalize(entry.name) }.getOrNull() == normalized) return true
            }
            @Suppress("UNREACHABLE_CODE") false
        }
    } catch (_: Exception) { false }

    fun normalize(raw: String): String {
        val slash = raw.replace('\\', '/')
        if (slash.startsWith("/") || Regex("^[A-Za-z]:/").containsMatchIn(slash)) throw SecurityException("absolute ZIP path")
        val result = ArrayDeque<String>()
        for (part in slash.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (result.isEmpty()) throw SecurityException("path traversal") else result.removeLast()
                else -> result.addLast(part)
            }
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
                if (entry.isDirectory) { input.closeEntry(); continue }
                val path = normalize(entry.name)
                val data = input.readBytesLimited(MAX_TOTAL - total)
                total += data.size
                result += ZipItem(path, data)
            }
        }
        return result
    }

    internal fun zipStart(bytes: ByteArray): ByteArray {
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
        val entries = ZipSupport.read(ZipSupport.zipStart(bytes))
        val byPath = entries.associateBy { it.path }
        val cardEntry = byPath["card.json"] ?: return validationError("missing_card_json")
        val raw = cardEntry.bytes
        val document = parseJsonDocument(raw)
        val root = document.root as? JsonObject ?: return validationError("invalid_card", "card.json must be an object")
        val detected = tolerantSpecVersion(document)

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
                bytes,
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
        val originalArchive = ZipSupport.zipStart(original)
        val existing = ZipSupport.read(originalArchive)
        val originalCardBytes = existing.firstOrNull { it.path == "card.json" }?.bytes
        val unchanged = originalCardBytes != null &&
            (if (card.rawJsonBytes.isNotEmpty()) card.rawJsonBytes.contentEquals(originalCardBytes)
            else runCatching { parseJsonDocument(originalCardBytes).canonicalEquals(card.rawJson) }.getOrDefault(false))
        if (unchanged) {
            return DomainResult.Ok(original)
        }
        val nextCardBytes = jsonBytes(card)
        var replaced = false
        val entries = existing.map {
            if (it.path == "card.json") {
                replaced = true
                it.copy(bytes = nextCardBytes)
            } else it
        }.let { list -> if (replaced) list else listOf(ZipItem("card.json", nextCardBytes)) + list }
        DomainResult.Ok(ZipSupport.write(entries))
    } catch (e: SecurityException) {
        validationError("invalid_zip_security", e.message ?: "invalid ZIP")
    } catch (e: Exception) {
        validationError("invalid_charx", e.message ?: "invalid CharX")
    }

    /**
     * Streams and extracts a single embedded asset from a CharX/ZIP container without decompressing unrelated entries.
     * Supports `assets/...`, `embeded://assets/...`, `embedded://assets/...`, `__asset:...`, leading slashes, and
     * case-insensitive fallback, while strictly rejecting `..` path traversal, absolute paths, and `card.json`.
     */
    fun extractAsset(
        zipBytes: ByteArray,
        assetPath: String,
        maxBytes: Int = MAX_ASSET_BYTES,
    ): ByteArray? {
        if (maxBytes <= 0 || zipBytes.size < 4 || !ZipSupport.isZip(zipBytes)) return null
        val normalized = normalizeAssetLookupPath(assetPath) ?: return null
        val candidates = buildList {
            add(normalized)
            if (!normalized.startsWith("assets/", ignoreCase = true)) {
                add("assets/$normalized")
            }
        }
        return runCatching {
            val archive = ZipSupport.zipStart(zipBytes)
            var fallbackMatch: ByteArray? = null
            var entryCount = 0
            ZipInputStream(ByteArrayInputStream(archive)).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (++entryCount > MAX_ZIP_ENTRIES) return@runCatching null
                    if (entry.isDirectory) {
                        input.closeEntry()
                        continue
                    }
                    val entryPath = runCatching { ZipSupport.normalize(entry.name) }.getOrNull()
                    if (entryPath == null || isReservedMetadataPath(entryPath)) {
                        input.closeEntry()
                        continue
                    }
                    val exactMatch = candidates.any { it == entryPath }
                    val ciMatch = !exactMatch && fallbackMatch == null && candidates.any { it.equals(entryPath, ignoreCase = true) }
                    if (exactMatch) {
                        val bytes = readCapped(input, maxBytes)
                        input.closeEntry()
                        return@runCatching bytes
                    } else if (ciMatch) {
                        fallbackMatch = readCapped(input, maxBytes)
                        input.closeEntry()
                    } else {
                        input.closeEntry()
                    }
                }
            }
            fallbackMatch
        }.getOrNull()
    }

    /**
     * Lists normalized embedded asset paths inside a CharX/ZIP container (excluding `card.json` / `manifest.json`).
     */
    fun listAssetPaths(zipBytes: ByteArray): List<String> {
        if (zipBytes.size < 4 || !ZipSupport.isZip(zipBytes)) return emptyList()
        return runCatching {
            val archive = ZipSupport.zipStart(zipBytes)
            val paths = mutableListOf<String>()
            var entryCount = 0
            ZipInputStream(ByteArrayInputStream(archive)).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    if (++entryCount > MAX_ZIP_ENTRIES) break
                    if (!entry.isDirectory) {
                        val normalized = runCatching { ZipSupport.normalize(entry.name) }.getOrNull()
                        if (normalized != null && !isReservedMetadataPath(normalized)) {
                            paths += normalized
                        }
                    }
                    input.closeEntry()
                }
            }
            paths
        }.getOrDefault(emptyList())
    }

    private fun readCapped(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (out.size() + count > maxBytes) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun isReservedMetadataPath(normalizedPath: String): Boolean =
        normalizedPath.equals("card.json", ignoreCase = true) ||
            normalizedPath.equals("manifest.json", ignoreCase = true)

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
            val path = runCatching { embeddedPath(uri) }.getOrNull()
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
        val rawPath = normalizedUri.substring(prefix.length).trimStart('/')
        return ZipSupport.normalize(rawPath)
    }

    companion object {
        const val MAX_ASSET_BYTES = 16 * 1024 * 1024
        private const val MAX_ZIP_ENTRIES = 8192
        private val EMBEDDED_PREFIXES = listOf("embeded://", "embedded://", "__asset:")
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "apng", "avif", "bmp", "jfif")

        /**
         * Normalizes a CharX asset lookup path while strictly rejecting `..` traversal, drive prefixes,
         * null bytes, and reserved card metadata filenames.
         */
        fun normalizeAssetLookupPath(rawPath: String): String? {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty() || trimmed.indexOf('\u0000') >= 0) return null
            val lower = trimmed.lowercase()
            val prefix = EMBEDDED_PREFIXES.firstOrNull { lower.startsWith(it) }
            val stripped = if (prefix != null) trimmed.substring(prefix.length) else trimmed
            val slash = stripped.replace('\\', '/')
            if (Regex("^[A-Za-z]:/").containsMatchIn(slash)) return null
            val withoutLeadingSlash = slash.trimStart('/')
            if (withoutLeadingSlash.isEmpty() || Regex("^[A-Za-z]:/").containsMatchIn(withoutLeadingSlash)) return null
            val segments = mutableListOf<String>()
            for (part in withoutLeadingSlash.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> return null
                    else -> segments += part
                }
            }
            if (segments.isEmpty()) return null
            val joined = segments.joinToString("/")
            if (joined.equals("card.json", ignoreCase = true) || joined.equals("manifest.json", ignoreCase = true)) {
                return null
            }
            return joined
        }
    }
}
