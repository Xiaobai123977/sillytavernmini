package com.stmini.app.webview

import com.stmini.core.model.CardContainerFormat
import com.stmini.core.model.CharacterId
import com.stmini.core.model.CharacterSummary
import com.stmini.core.model.PersonaId
import com.stmini.core.model.PersonaSummary
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.storage.codec.CharxCardCodec
import com.stmini.core.storage.codec.PngCardCodec
import com.stmini.core.storage.repository.CharacterContainerSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Resolved local binary asset returned to [WebViewRequestInterceptor] for HOST_ORIGIN virtual asset routes.
 */
data class LocalAssetPayload(
    val bytes: ByteArray,
    val mimeType: String,
    val cacheControl: String = DEFAULT_CACHE_CONTROL,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LocalAssetPayload) return false
        return bytes.contentEquals(other.bytes) &&
            mimeType == other.mimeType &&
            cacheControl == other.cacheControl
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + cacheControl.hashCode()
        return result
    }

    companion object {
        const val DEFAULT_CACHE_CONTROL = "no-store"
    }
}

/**
 * Active character/persona context used to resolve context-relative routes such as
 * `/assets/<path>`, `/avatar/char`, and `/avatar/user`.
 */
data class WebViewActiveAssetContext(
    val characterId: CharacterId? = null,
    val personaId: PersonaId? = null,
)

/**
 * Decoupled resolver boundary for local virtual assets served on [HOST_ORIGIN].
 * Implementations must be thread-safe because Chromium invokes `shouldInterceptRequest` on IO threads.
 */
interface WebViewLocalAssetResolver {
    /**
     * Resolves a local virtual path (e.g. `/assets/bg.png`, `/card-assets/<id>/bg.png`,
     * `/avatar/char`, `/characters/Alice.png`, `/avatar/user`, `/User%20Avatars/me.png`, `/media/<id>`).
     * Returns `null` if the path is invalid/disallowed or the asset does not exist.
     */
    fun resolve(rawPath: String): LocalAssetPayload?

    /** Updates the currently active character and persona for context-relative routes. */
    fun updateActiveContext(characterId: CharacterId? = null, personaId: PersonaId? = null) {}

    /** Releases any cached decoded asset bytes. */
    fun clearCache() {}
}

/** Parsed, normalized local virtual asset route on [HOST_ORIGIN]. */
sealed interface LocalAssetRoute {
    data class ActiveCardAsset(val relativePath: String) : LocalAssetRoute
    data class CharacterCardAsset(val characterId: CharacterId, val relativePath: String) : LocalAssetRoute
    data object ActiveCharacterAvatar : LocalAssetRoute
    data class CharacterAvatar(val characterId: CharacterId) : LocalAssetRoute
    data class LegacyCharacterAvatar(val nameOrFile: String) : LocalAssetRoute
    data object ActivePersonaAvatar : LocalAssetRoute
    data class PersonaAvatar(val personaId: PersonaId) : LocalAssetRoute
    data class LegacyUserAvatar(val nameOrFile: String) : LocalAssetRoute
    data class MediaBlob(val blobId: String) : LocalAssetRoute
}

/**
 * Path normalization, traversal defense, and virtual route parser for HOST_ORIGIN local assets.
 */
object WebViewLocalAssetRoutes {
    const val ACTIVE_CHAR_AVATAR_PATH = "/avatar/char"
    const val ACTIVE_USER_AVATAR_PATH = "/avatar/user"
    const val ASSETS_PREFIX = "/assets/"
    const val CARD_ASSETS_PREFIX = "/card-assets/"
    const val CHARACTERS_PREFIX = "/characters/"
    const val USER_AVATARS_PREFIX = "/User Avatars/"
    const val MEDIA_PREFIX = "/media/"

    private val DRIVE_SEGMENT_REGEX = Regex("^[A-Za-z]:$")

    /**
     * Returns true if [rawPath] targets one of the local virtual asset route namespaces on [HOST_ORIGIN],
     * even if the path later fails traversal validation (so the interceptor can return 404 instead of 403/pass-through).
     */
    fun isLocalAssetPath(rawPath: String): Boolean {
        val pathOnly = stripQueryAndFragment(rawPath).replace('\\', '/')
        if (!pathOnly.startsWith('/')) return false
        val firstRawSegment = pathOnly.drop(1).substringBefore('/')
        if (firstRawSegment.isEmpty()) return false
        val firstSegment = percentDecodePath(firstRawSegment) ?: firstRawSegment
        return firstSegment == "assets" ||
            firstSegment == "card-assets" ||
            firstSegment == "avatar" ||
            firstSegment == "characters" ||
            firstSegment == "media" ||
            firstSegment.equals("User Avatars", ignoreCase = true)
    }

    /**
     * Normalizes, URL-decodes, and validates [rawPath], rejecting any `..` directory traversal,
     * null bytes, control characters, or drive prefixes.
     */
    fun parseRoute(rawPath: String): LocalAssetRoute? {
        val pathOnly = stripQueryAndFragment(rawPath)
        if (pathOnly.isEmpty() || !pathOnly.startsWith('/')) return null
        if (containsForbiddenControlOrNull(pathOnly)) return null

        // Check raw segments before decoding to reject literal `..` early.
        val rawSlash = pathOnly.replace('\\', '/')
        if (rawSlash.split('/').any { it == ".." }) return null

        val decoded = percentDecodePath(rawSlash) ?: return null
        if (containsForbiddenControlOrNull(decoded)) return null

        val normalizedSlash = decoded.replace('\\', '/')
        if (!normalizedSlash.startsWith('/')) return null

        val segments = mutableListOf<String>()
        for (part in normalizedSlash.split('/')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." -> return null
                DRIVE_SEGMENT_REGEX.matches(part) -> return null
                else -> segments += part
            }
        }
        if (segments.isEmpty()) return null

        val head = segments[0]
        return when {
            head == "assets" && segments.size >= 2 ->
                LocalAssetRoute.ActiveCardAsset(segments.drop(1).joinToString("/"))
            head == "card-assets" && segments.size >= 3 ->
                LocalAssetRoute.CharacterCardAsset(
                    characterId = CharacterId(segments[1]),
                    relativePath = segments.drop(2).joinToString("/"),
                )
            head == "avatar" && segments.size == 2 && segments[1] == "char" ->
                LocalAssetRoute.ActiveCharacterAvatar
            head == "avatar" && segments.size == 3 && segments[1] == "char" ->
                LocalAssetRoute.CharacterAvatar(CharacterId(segments[2]))
            head == "avatar" && segments.size == 2 && segments[1] == "user" ->
                LocalAssetRoute.ActivePersonaAvatar
            head == "avatar" && segments.size == 3 && segments[1] == "user" ->
                LocalAssetRoute.PersonaAvatar(PersonaId(segments[2]))
            head == "characters" && segments.size >= 2 ->
                LocalAssetRoute.LegacyCharacterAvatar(segments.drop(1).joinToString("/"))
            head.equals("User Avatars", ignoreCase = true) && segments.size >= 2 ->
                LocalAssetRoute.LegacyUserAvatar(segments.drop(1).joinToString("/"))
            head == "media" && segments.size >= 2 ->
                LocalAssetRoute.MediaBlob(segments.drop(1).joinToString("/"))
            else -> null
        }
    }

    /**
     * RFC 3986 percent-decoder for URL paths (preserves literal `+` instead of converting to space).
     * Returns `null` on malformed `%` escape sequences.
     */
    fun percentDecodePath(raw: String): String? {
        if (raw.indexOf('%') < 0) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = hexDigit(raw[i + 1])
                val lo = hexDigit(raw[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i++
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun stripQueryAndFragment(raw: String): String {
        val qIdx = raw.indexOf('?')
        val hIdx = raw.indexOf('#')
        val end = when {
            qIdx >= 0 && hIdx >= 0 -> minOf(qIdx, hIdx)
            qIdx >= 0 -> qIdx
            hIdx >= 0 -> hIdx
            else -> raw.length
        }
        return raw.substring(0, end)
    }

    private fun containsForbiddenControlOrNull(value: String): Boolean {
        for (ch in value) {
            if (ch.code < 0x20 || ch.code == 0x7F) return true
        }
        return false
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }
}

/**
 * MIME type inference by file extension and binary magic-byte header sniffing.
 */
object WebViewAssetMimeTypes {
    private val EXTENSION_TO_MIME: Map<String, String> = mapOf(
        // Images
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "jfif" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "avif" to "image/avif",
        "apng" to "image/apng",
        "svg" to "image/svg+xml",
        "ico" to "image/x-icon",
        "bmp" to "image/bmp",
        // Audio
        "mp3" to "audio/mpeg",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "wav" to "audio/wav",
        "m4a" to "audio/mp4",
        "flac" to "audio/flac",
        // Video
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        // Fonts
        "woff2" to "font/woff2",
        "woff" to "font/woff",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        // Web / Text
        "css" to "text/css",
        "js" to "application/javascript",
        "mjs" to "application/javascript",
        "json" to "application/json",
        "html" to "text/html",
        "htm" to "text/html",
        "txt" to "text/plain",
    )

    fun fromExtension(pathOrExt: String?): String? {
        if (pathOrExt.isNullOrBlank()) return null
        val clean = pathOrExt.substringBefore('?').substringBefore('#').trim()
        if (clean.isEmpty()) return null
        val lastSegment = clean.replace('\\', '/').substringAfterLast('/')
        val ext = if ('.' in lastSegment) {
            lastSegment.substringAfterLast('.').lowercase()
        } else {
            lastSegment.lowercase()
        }
        return EXTENSION_TO_MIME[ext]
    }

    fun sniffMagicBytes(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            return "image/gif"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        ) {
            val tag = String(bytes, 8, 4, Charsets.ISO_8859_1)
            if (tag == "WEBP") return "image/webp"
            if (tag == "WAVE") return "audio/wav"
        }
        if (bytes.size >= 12 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            val brand = String(bytes, 8, 4, Charsets.ISO_8859_1)
            if (brand == "avif" || brand == "avis") return "image/avif"
        }
        if (bytes.size >= 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) {
            return "image/bmp"
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x01.toByte() &&
            bytes[3] == 0x00.toByte()
        ) {
            return "image/x-icon"
        }
        if (bytes.size >= 4) {
            val sig4 = String(bytes, 0, 4, Charsets.ISO_8859_1)
            when (sig4) {
                "OggS" -> return "audio/ogg"
                "fLaC" -> return "audio/flac"
                "wOF2" -> return "font/woff2"
                "wOFF" -> return "font/woff"
            }
        }
        if (bytes.size >= 3 &&
            bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()
        ) {
            return "audio/mpeg"
        }
        if (bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            (bytes[1].toInt() and 0xE0) == 0xE0 &&
            (bytes[1].toInt() and 0x06) != 0
        ) {
            return "audio/mpeg"
        }
        // Text-based SVG check on small header prefix
        if (bytes.size >= 4) {
            val headLen = minOf(bytes.size, 512)
            val head = String(bytes, 0, headLen, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (head.startsWith("<svg", ignoreCase = true) ||
                (head.startsWith("<?xml", ignoreCase = true) && head.contains("<svg", ignoreCase = true))
            ) {
                return "image/svg+xml"
            }
        }
        return null
    }

    fun infer(pathOrExt: String?, bytes: ByteArray? = null, preferSniffForImages: Boolean = false): String {
        if (preferSniffForImages && bytes != null) {
            sniffMagicBytes(bytes)?.let { return it }
        }
        fromExtension(pathOrExt)?.let { return it }
        if (bytes != null) {
            sniffMagicBytes(bytes)?.let { return it }
        }
        return "application/octet-stream"
    }
}

/**
 * Default decoupled implementation of [WebViewLocalAssetResolver].
 *
 * Resolves:
 * - Card embedded assets (`/assets/<relPath>`, `/card-assets/<characterId>/<relPath>`) across
 *   CCv3 `data.assets[]` (`embeded://`, `embedded://`, `__asset:`, `ccdefault:`, `data:...;base64,...`),
 *   CharX/BYAF ZIP `assets/`, PNG `chara-ext-asset_*`, and persisted character asset blobs.
 * - Character avatars (`/avatar/char`, `/avatar/char/<characterId>`, `/characters/<nameOrFile>`).
 * - User / persona avatars (`/avatar/user`, `/avatar/user/<personaId>`, `/User Avatars/<nameOrFile>`),
 *   including CCv3 `user_icon` fallback when active card supplies one.
 * - Local media attachments (`/media/<blobId>`).
 *
 * Uses bounded LRU caches keyed by `(characterId, revision)` so multi-image cards do not repeatedly
 * decompress ZIP or PNG containers.
 */
class DefaultWebViewLocalAssetResolver(
    private val characterSnapshotProvider: (CharacterId) -> CharacterContainerSnapshot? = { null },
    private val characterAvatarProvider: (CharacterId) -> ByteArray? = { null },
    private val charactersProvider: () -> List<CharacterSummary> = { emptyList() },
    private val personasProvider: () -> List<PersonaSummary> = { emptyList() },
    private val personaDocumentProvider: (PersonaId) -> RawJsonDocument? = { null },
    private val personaAvatarProvider: (PersonaId) -> ByteArray? = { null },
    private val mediaBlobProvider: (String) -> ByteArray? = { null },
    private val characterAssetBlobProvider: (CharacterId, String) -> ByteArray? = { _, _ -> null },
    private val userAvatarBlobProvider: (String) -> ByteArray? = { null },
    private val fallbackContextProvider: () -> WebViewActiveAssetContext = { WebViewActiveAssetContext() },
    private val pngCodec: PngCardCodec = PngCardCodec(),
    private val charxCodec: CharxCardCodec = CharxCardCodec(),
    private val maxSingleAssetBytes: Int = DEFAULT_MAX_SINGLE_ASSET_BYTES,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
) : WebViewLocalAssetResolver {

    @Volatile
    private var explicitContext: WebViewActiveAssetContext? = null

    private val cacheLock = Any()

    private data class AssetCacheKey(
        val characterId: CharacterId,
        val revision: Long,
        val relPath: String,
    )

    private data class PngIndexCacheKey(
        val characterId: CharacterId,
        val revision: Long,
    )

    private data class CachedPngIndex(
        val entries: Map<String, ByteArray>,
        val totalBytes: Long,
    )

    private val assetCache = LinkedHashMap<AssetCacheKey, LocalAssetPayload>(32, 0.75f, true)
    private var assetCacheBytes: Long = 0L

    private val pngIndexCache = LinkedHashMap<PngIndexCacheKey, CachedPngIndex>(8, 0.75f, true)
    private var pngIndexCacheBytes: Long = 0L

    override fun updateActiveContext(characterId: CharacterId?, personaId: PersonaId?) {
        explicitContext = WebViewActiveAssetContext(characterId, personaId)
    }

    override fun clearCache() {
        synchronized(cacheLock) {
            assetCache.clear()
            assetCacheBytes = 0L
            pngIndexCache.clear()
            pngIndexCacheBytes = 0L
        }
    }

    override fun resolve(rawPath: String): LocalAssetPayload? {
        val route = WebViewLocalAssetRoutes.parseRoute(rawPath) ?: return null
        return when (route) {
            is LocalAssetRoute.ActiveCardAsset -> {
                val charId = effectiveCharacterId() ?: return null
                resolveCardAsset(charId, route.relativePath)
            }
            is LocalAssetRoute.CharacterCardAsset ->
                resolveCardAsset(route.characterId, route.relativePath)
            LocalAssetRoute.ActiveCharacterAvatar -> {
                val charId = effectiveCharacterId() ?: return null
                resolveCharacterAvatar(charId, pathHint = null)
            }
            is LocalAssetRoute.CharacterAvatar ->
                resolveCharacterAvatar(route.characterId, pathHint = null)
            is LocalAssetRoute.LegacyCharacterAvatar ->
                resolveLegacyCharacterAvatar(route.nameOrFile)
            LocalAssetRoute.ActivePersonaAvatar ->
                resolvePersonaAvatar(effectivePersonaId(), pathHint = null)
            is LocalAssetRoute.PersonaAvatar ->
                resolvePersonaAvatar(route.personaId, pathHint = null)
            is LocalAssetRoute.LegacyUserAvatar ->
                resolveLegacyUserAvatar(route.nameOrFile)
            is LocalAssetRoute.MediaBlob ->
                resolveMediaBlob(route.blobId)
        }
    }

    private fun effectiveCharacterId(): CharacterId? =
        explicitContext?.characterId ?: fallbackContextProvider().characterId

    private fun effectivePersonaId(): PersonaId? =
        explicitContext?.personaId ?: fallbackContextProvider().personaId

    private fun resolveCardAsset(characterId: CharacterId, relativePath: String): LocalAssetPayload? {
        val snapshot = characterSnapshotProvider(characterId) ?: return null
        val cacheKey = AssetCacheKey(characterId, snapshot.revision, relativePath)
        synchronized(cacheLock) {
            assetCache[cacheKey]?.let { return it }
        }

        val resolved = resolveCardAssetUncached(snapshot, relativePath) ?: return null
        if (resolved.bytes.size > maxSingleAssetBytes) return null
        putAssetCache(cacheKey, resolved)
        return resolved
    }

    private fun resolveCardAssetUncached(
        snapshot: CharacterContainerSnapshot,
        relativePath: String,
    ): LocalAssetPayload? {
        // 1. Check CCv3 data.assets[] declarations first.
        val ccv3Assets = parseCcv3Assets(snapshot.document)
        val matchedEntry = findMatchingCcv3Asset(ccv3Assets, relativePath)
        if (matchedEntry != null) {
            resolveCcv3AssetEntry(snapshot, matchedEntry, relativePath)?.let { return it }
        }

        // 2. Direct lookup in CharX / BYAF ZIP container.
        val container = snapshot.originalContainer
        if (container != null &&
            (snapshot.containerFormat == CardContainerFormat.CHARX || snapshot.containerFormat == CardContainerFormat.BYAF)
        ) {
            val bytes = charxCodec.extractAsset(container, relativePath, maxBytes = maxSingleAssetBytes)
            if (bytes != null) {
                val mime = WebViewAssetMimeTypes.infer(relativePath, bytes)
                return LocalAssetPayload(bytes, mime)
            }
        }

        // 3. Direct lookup in PNG `chara-ext-asset_*` chunks.
        if (container != null && snapshot.containerFormat == CardContainerFormat.PNG) {
            val pngAssets = getPngEmbeddedAssets(snapshot)
            val bytes = lookupPngAsset(pngAssets, relativePath)
            if (bytes != null && bytes.size <= maxSingleAssetBytes) {
                val mime = WebViewAssetMimeTypes.infer(relativePath, bytes)
                return LocalAssetPayload(bytes, mime)
            }
        }

        // 4. Persisted character asset blob fallback.
        val blobBytes = characterAssetBlobProvider(snapshot.id, relativePath)
            ?: relativePath.removePrefix("assets/").takeIf { it != relativePath }
                ?.let { characterAssetBlobProvider(snapshot.id, it) }
        if (blobBytes != null && blobBytes.size <= maxSingleAssetBytes) {
            val mime = WebViewAssetMimeTypes.infer(relativePath, blobBytes)
            return LocalAssetPayload(blobBytes, mime)
        }

        return null
    }

    private fun resolveCcv3AssetEntry(
        snapshot: CharacterContainerSnapshot,
        entry: Ccv3AssetDescriptor,
        requestedPath: String,
    ): LocalAssetPayload? {
        val uri = entry.uri.trim()
        if (uri.isEmpty()) return null
        val lower = uri.lowercase()

        // ccdefault:
        if (lower == "ccdefault:") {
            if (entry.type.equals("user_icon", ignoreCase = true)) {
                return resolvePersonaAvatar(effectivePersonaId(), pathHint = entry.ext)
            }
            return resolveCharacterAvatar(snapshot.id, pathHint = entry.ext.ifBlank { requestedPath })
        }

        // Inline data: URL (base64)
        if (lower.startsWith("data:")) {
            return decodeDataUrl(uri, entry.ext.ifBlank { requestedPath })
        }

        val extHint = entry.ext.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
            ?: requestedPath
        val container = snapshot.originalContainer ?: return null

        // __asset:<key> (primarily PNG chara-ext-asset_:, with ZIP fallback)
        if (lower.startsWith("__asset:")) {
            val key = uri.substring("__asset:".length)
            if (snapshot.containerFormat == CardContainerFormat.PNG) {
                val pngAssets = getPngEmbeddedAssets(snapshot)
                val bytes = lookupPngAsset(pngAssets, key)
                if (bytes != null && bytes.size <= maxSingleAssetBytes) {
                    return LocalAssetPayload(bytes, WebViewAssetMimeTypes.infer(extHint, bytes))
                }
            }
            if (snapshot.containerFormat == CardContainerFormat.CHARX || snapshot.containerFormat == CardContainerFormat.BYAF) {
                val bytes = charxCodec.extractAsset(container, key, maxBytes = maxSingleAssetBytes)
                if (bytes != null) {
                    return LocalAssetPayload(bytes, WebViewAssetMimeTypes.infer(extHint, bytes))
                }
            }
            return null
        }

        // embeded:// or embedded:// (primarily CharX ZIP, with PNG fallback)
        if (lower.startsWith("embeded://") || lower.startsWith("embedded://")) {
            if (snapshot.containerFormat == CardContainerFormat.CHARX || snapshot.containerFormat == CardContainerFormat.BYAF) {
                val bytes = charxCodec.extractAsset(container, uri, maxBytes = maxSingleAssetBytes)
                if (bytes != null) {
                    return LocalAssetPayload(bytes, WebViewAssetMimeTypes.infer(extHint, bytes))
                }
            }
            if (snapshot.containerFormat == CardContainerFormat.PNG) {
                val key = uri.substringAfter("://")
                val pngAssets = getPngEmbeddedAssets(snapshot)
                val bytes = lookupPngAsset(pngAssets, key)
                if (bytes != null && bytes.size <= maxSingleAssetBytes) {
                    return LocalAssetPayload(bytes, WebViewAssetMimeTypes.infer(extHint, bytes))
                }
            }
            return null
        }

        return null
    }

    private fun resolveCharacterAvatar(characterId: CharacterId, pathHint: String?): LocalAssetPayload? {
        val bytes = characterAvatarProvider(characterId)
            ?.takeIf { it.isNotEmpty() && it.size <= maxSingleAssetBytes }
            ?: return null
        val mime = WebViewAssetMimeTypes.infer(pathHint, bytes, preferSniffForImages = true)
        return LocalAssetPayload(bytes, mime)
    }

    private fun resolveLegacyCharacterAvatar(nameOrFile: String): LocalAssetPayload? {
        val cleanName = nameOrFile.substringAfterLast('/').trim()
        if (cleanName.isEmpty()) return null
        val baseName = cleanName.substringBeforeLast('.', cleanName)
        val characters = charactersProvider()

        val matched = characters.firstOrNull { it.id.value == cleanName || it.id.value == baseName }
            ?: characters.firstOrNull { it.name.equals(cleanName, ignoreCase = true) || it.name.equals(baseName, ignoreCase = true) }
            ?: findCharacterByAvatarField(characters, cleanName, baseName)
            ?: effectiveCharacterId()?.let { activeId ->
                characters.firstOrNull { it.id == activeId }?.takeIf {
                    it.name.equals(baseName, ignoreCase = true) || it.id.value == baseName
                }
            }
            ?: return null

        return resolveCharacterAvatar(matched.id, pathHint = cleanName)
    }

    private fun findCharacterByAvatarField(
        characters: List<CharacterSummary>,
        cleanName: String,
        baseName: String,
    ): CharacterSummary? {
        for (summary in characters) {
            val snapshot = characterSnapshotProvider(summary.id) ?: continue
            val root = snapshot.document.root as? JsonObject ?: continue
            val data = (root["data"] as? JsonObject) ?: root
            val avatarField = (data["avatar"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (avatarField.isNotEmpty()) {
                val avatarFile = avatarField.replace('\\', '/').substringAfterLast('/')
                if (avatarFile.equals(cleanName, ignoreCase = true) ||
                    avatarFile.substringBeforeLast('.', avatarFile).equals(baseName, ignoreCase = true)
                ) {
                    return summary
                }
            }
        }
        return null
    }

    private fun resolvePersonaAvatar(personaId: PersonaId?, pathHint: String?): LocalAssetPayload? {
        val targetId = personaId ?: personasProvider().firstOrNull { it.isDefault }?.id
        if (targetId != null) {
            readPersonaAvatarBytes(targetId)?.let { bytes ->
                val mime = WebViewAssetMimeTypes.infer(pathHint, bytes, preferSniffForImages = true)
                return LocalAssetPayload(bytes, mime)
            }
        }
        // Fallback: CCv3 active character `user_icon` asset if defined.
        return resolveActiveCardUserIcon(nameHint = null)
    }

    private fun resolveLegacyUserAvatar(nameOrFile: String): LocalAssetPayload? {
        val cleanName = nameOrFile.substringAfterLast('/').trim()
        if (cleanName.isEmpty()) return null
        val baseName = cleanName.substringBeforeLast('.', cleanName)

        // 1. Direct user-avatar blob match (e.g. imported ST User Avatars filename)
        val directBlob = userAvatarBlobProvider(cleanName) ?: userAvatarBlobProvider(baseName)
        if (directBlob != null && directBlob.isNotEmpty() && directBlob.size <= maxSingleAssetBytes) {
            val mime = WebViewAssetMimeTypes.infer(cleanName, directBlob, preferSniffForImages = true)
            return LocalAssetPayload(directBlob, mime)
        }

        // 2. Match against personas by ID, name, or document avatar filename
        val personas = personasProvider()
        val matched = personas.firstOrNull { it.id.value == cleanName || it.id.value == baseName }
            ?: personas.firstOrNull { it.name.equals(cleanName, ignoreCase = true) || it.name.equals(baseName, ignoreCase = true) }
            ?: findPersonaByAvatarField(personas, cleanName, baseName)
        if (matched != null) {
            readPersonaAvatarBytes(matched.id)?.let { bytes ->
                val mime = WebViewAssetMimeTypes.infer(cleanName, bytes, preferSniffForImages = true)
                return LocalAssetPayload(bytes, mime)
            }
        }

        // 3. Standard SillyTavern default user avatar names fall back to active/default persona
        if (baseName.equals("user-default", ignoreCase = true) || baseName.equals("default", ignoreCase = true)) {
            resolvePersonaAvatar(effectivePersonaId(), pathHint = cleanName)?.let { return it }
        }

        // 4. CCv3 active character `user_icon` matching requested name
        return resolveActiveCardUserIcon(nameHint = baseName)
    }

    private fun findPersonaByAvatarField(
        personas: List<PersonaSummary>,
        cleanName: String,
        baseName: String,
    ): PersonaSummary? {
        for (summary in personas) {
            val doc = personaDocumentProvider(summary.id) ?: continue
            val root = doc.root as? JsonObject ?: continue
            val avatarField = (root["avatar"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (avatarField.isNotEmpty() && !avatarField.startsWith("data:", ignoreCase = true)) {
                val file = avatarField.replace('\\', '/').substringAfterLast('/')
                if (file.equals(cleanName, ignoreCase = true) ||
                    file.substringBeforeLast('.', file).equals(baseName, ignoreCase = true)
                ) {
                    return summary
                }
            }
        }
        return null
    }

    private fun readPersonaAvatarBytes(personaId: PersonaId): ByteArray? {
        personaAvatarProvider(personaId)
            ?.takeIf { it.isNotEmpty() && it.size <= maxSingleAssetBytes }
            ?.let { return it }

        val doc = personaDocumentProvider(personaId) ?: return null
        val root = doc.root as? JsonObject ?: return null

        // Support media/blob ID references in persona document
        for (key in listOf("avatarMediaId", "avatar_media_id", "avatarBlobId", "avatar_blob_id")) {
            val ref = (root[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (ref.isNotEmpty()) {
                mediaBlobProvider(ref)?.takeIf { it.isNotEmpty() && it.size <= maxSingleAssetBytes }?.let { return it }
            }
        }
        // Support inline data URL or base64 avatar stored in persona document
        for (key in listOf("avatarData", "avatarBase64", "avatar")) {
            val raw = (root[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (raw.startsWith("data:", ignoreCase = true)) {
                decodeDataUrl(raw, null)?.bytes?.let { return it }
            }
        }
        return null
    }

    private fun resolveActiveCardUserIcon(nameHint: String?): LocalAssetPayload? {
        val charId = effectiveCharacterId() ?: return null
        val snapshot = characterSnapshotProvider(charId) ?: return null
        val userIcons = parseCcv3Assets(snapshot.document)
            .filter { it.type.equals("user_icon", ignoreCase = true) && !it.uri.equals("ccdefault:", ignoreCase = true) }
        if (userIcons.isEmpty()) return null
        val chosen = if (nameHint != null) {
            userIcons.firstOrNull { it.name.equals(nameHint, ignoreCase = true) }
        } else {
            userIcons.firstOrNull { it.name.equals("main", ignoreCase = true) } ?: userIcons.first()
        } ?: return null
        return resolveCcv3AssetEntry(snapshot, chosen, chosen.name)
    }

    private fun resolveMediaBlob(blobId: String): LocalAssetPayload? {
        val clean = blobId.trim()
        if (clean.isEmpty()) return null
        val bytes = mediaBlobProvider(clean)
            ?: clean.substringBeforeLast('.', "").takeIf { it.isNotEmpty() && it != clean }
                ?.let { mediaBlobProvider(it) }
            ?: return null
        if (bytes.isEmpty() || bytes.size > maxSingleAssetBytes) return null
        val mime = WebViewAssetMimeTypes.infer(clean, bytes)
        return LocalAssetPayload(bytes, mime)
    }

    private fun getPngEmbeddedAssets(snapshot: CharacterContainerSnapshot): Map<String, ByteArray> {
        val container = snapshot.originalContainer ?: return emptyMap()
        val key = PngIndexCacheKey(snapshot.id, snapshot.revision)
        synchronized(cacheLock) {
            pngIndexCache[key]?.let { return it.entries }
        }
        val extracted = pngCodec.extractEmbeddedAssets(
            pngBytes = container,
            maxAssetBytes = maxSingleAssetBytes,
            maxTotalBytes = maxCacheBytes.coerceAtLeast(maxSingleAssetBytes.toLong()),
        )
        val totalBytes = extracted.values.sumOf { it.size.toLong() }
        if (totalBytes <= maxCacheBytes) {
            synchronized(cacheLock) {
                pngIndexCache.remove(key)?.let { pngIndexCacheBytes -= it.totalBytes }
                while (pngIndexCache.isNotEmpty() &&
                    (pngIndexCache.size >= MAX_PNG_INDEX_CACHE_CHARACTERS || pngIndexCacheBytes + totalBytes > maxCacheBytes)
                ) {
                    val eldest = pngIndexCache.entries.iterator().next()
                    pngIndexCacheBytes -= eldest.value.totalBytes
                    pngIndexCache.remove(eldest.key)
                }
                pngIndexCache[key] = CachedPngIndex(extracted, totalBytes)
                pngIndexCacheBytes += totalBytes
            }
        }
        return extracted
    }

    private fun lookupPngAsset(pngAssets: Map<String, ByteArray>, rawKey: String): ByteArray? {
        if (pngAssets.isEmpty()) return null
        val normalized = rawKey.replace('\\', '/').trimStart('/')
        val candidates = linkedSetOf(normalized)
        if (normalized.startsWith("assets/", ignoreCase = true)) {
            candidates += normalized.substring("assets/".length)
        } else {
            candidates += "assets/$normalized"
        }
        val withoutExt = normalized.substringBeforeLast('.', "")
        if (withoutExt.isNotEmpty() && withoutExt != normalized) {
            candidates += withoutExt
            if (withoutExt.startsWith("assets/", ignoreCase = true)) {
                candidates += withoutExt.substring("assets/".length)
            }
        }
        for (candidate in candidates) {
            pngAssets[candidate]?.let { return it }
        }
        for (candidate in candidates) {
            pngAssets.entries.firstOrNull { it.key.equals(candidate, ignoreCase = true) }?.value?.let { return it }
        }
        return null
    }

    private fun putAssetCache(key: AssetCacheKey, payload: LocalAssetPayload) {
        val size = payload.bytes.size.toLong()
        if (size > maxCacheBytes || maxCacheEntries <= 0) return
        synchronized(cacheLock) {
            assetCache.remove(key)?.let { assetCacheBytes -= it.bytes.size.toLong() }
            while (assetCache.isNotEmpty() &&
                (assetCache.size >= maxCacheEntries || assetCacheBytes + size > maxCacheBytes)
            ) {
                val eldest = assetCache.entries.iterator().next()
                assetCacheBytes -= eldest.value.bytes.size.toLong()
                assetCache.remove(eldest.key)
            }
            assetCache[key] = payload
            assetCacheBytes += size
        }
    }

    private data class Ccv3AssetDescriptor(
        val type: String,
        val uri: String,
        val name: String,
        val ext: String,
    )

    private fun parseCcv3Assets(document: RawJsonDocument): List<Ccv3AssetDescriptor> {
        val root = document.root as? JsonObject ?: return emptyList()
        val data = (root["data"] as? JsonObject) ?: root
        val array = data["assets"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val uri = (obj["uri"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (uri.isEmpty()) return@mapNotNull null
            Ccv3AssetDescriptor(
                type = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                uri = uri,
                name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                ext = (obj["ext"] as? JsonPrimitive)?.contentOrNull?.trim()?.removePrefix(".").orEmpty(),
            )
        }
    }

    private fun findMatchingCcv3Asset(
        entries: List<Ccv3AssetDescriptor>,
        relativePath: String,
    ): Ccv3AssetDescriptor? {
        if (entries.isEmpty()) return null
        val normReq = relativePath.replace('\\', '/').trimStart('/')
        val reqWithAssets = if (normReq.startsWith("assets/", ignoreCase = true)) normReq else "assets/$normReq"
        val reqWithoutAssets = normReq.removePrefix("assets/").removePrefix("ASSETS/")
        val reqBase = reqWithoutAssets.substringBeforeLast('.', reqWithoutAssets)

        // 1. Exact URI-path match
        for (entry in entries) {
            val uriPath = stripEmbeddedScheme(entry.uri) ?: continue
            if (uriPath == normReq || uriPath == reqWithAssets || uriPath == reqWithoutAssets) return entry
        }
        // 2. Case-insensitive URI-path match
        for (entry in entries) {
            val uriPath = stripEmbeddedScheme(entry.uri) ?: continue
            if (uriPath.equals(normReq, ignoreCase = true) ||
                uriPath.equals(reqWithAssets, ignoreCase = true) ||
                uriPath.equals(reqWithoutAssets, ignoreCase = true)
            ) {
                return entry
            }
        }
        // 3. Match by type/name(.ext) or name(.ext)
        for (entry in entries) {
            if (entry.name.isEmpty()) continue
            val extSuffix = entry.ext.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }?.let { ".$it" }.orEmpty()
            val candidates = buildList {
                add(entry.name)
                if (extSuffix.isNotEmpty()) add("${entry.name}$extSuffix")
                if (entry.type.isNotEmpty()) {
                    add("${entry.type}/${entry.name}")
                    if (extSuffix.isNotEmpty()) {
                        add("${entry.type}/${entry.name}$extSuffix")
                        add("${entry.type}/images/${entry.name}$extSuffix")
                    }
                }
            }
            if (candidates.any { it.equals(reqWithoutAssets, ignoreCase = true) || it.equals(reqBase, ignoreCase = true) }) {
                return entry
            }
        }
        return null
    }

    private fun stripEmbeddedScheme(uri: String): String? {
        val trimmed = uri.trim()
        val lower = trimmed.lowercase()
        val stripped = when {
            lower.startsWith("embeded://") -> trimmed.substring("embeded://".length)
            lower.startsWith("embedded://") -> trimmed.substring("embedded://".length)
            lower.startsWith("__asset:") -> trimmed.substring("__asset:".length)
            else -> return null
        }
        return stripped.replace('\\', '/').trimStart('/')
    }

    private fun decodeDataUrl(uri: String, fallbackExtOrPath: String?): LocalAssetPayload? {
        val comma = uri.indexOf(',')
        if (comma < 5) return null
        val meta = uri.substring(5, comma)
        if (!meta.contains(";base64", ignoreCase = true)) return null
        val declaredMime = meta.substringBefore(';').trim().takeIf { it.contains('/') }
        val payload = uri.substring(comma + 1).filterNot { it.isWhitespace() }
        if (payload.isEmpty()) return null
        val estimatedMaxBytes = ((payload.length.toLong() + 3L) / 4L) * 3L
        if (estimatedMaxBytes > maxSingleAssetBytes.toLong() + 3L) return null
        val padded = when (payload.length % 4) {
            0 -> payload
            2 -> "$payload=="
            3 -> "$payload="
            else -> return null
        }
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > maxSingleAssetBytes) return null
        val mime = declaredMime ?: WebViewAssetMimeTypes.infer(fallbackExtOrPath, bytes)
        return LocalAssetPayload(bytes, mime)
    }

    companion object {
        const val DEFAULT_MAX_SINGLE_ASSET_BYTES = 16 * 1024 * 1024
        const val DEFAULT_MAX_CACHE_ENTRIES = 64
        const val DEFAULT_MAX_CACHE_BYTES = 24L * 1024L * 1024L
        private const val MAX_PNG_INDEX_CACHE_CHARACTERS = 4
    }
}
