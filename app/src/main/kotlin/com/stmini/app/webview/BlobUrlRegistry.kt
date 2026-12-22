package com.stmini.app.webview

/** Owns URLs minted in the trusted document. Opaque documents release their own URLs on unload. */
class BlobUrlRegistry(
    private val maxEntries: Int = 32,
    private val maxTotalBytes: Long = 16L * 1024 * 1024,
    private val revokeObjectUrl: (String) -> Unit,
) {
    data class Entry(val url: String, val ownerFrameId: String, val scopeEpoch: Long, val byteSize: Long, val createdAtEpochMs: Long)

    init { require(maxEntries > 0 && maxTotalBytes > 0) }
    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    private var totalBytes = 0L

    fun register(entry: Entry): Boolean {
        require(entry.ownerFrameId.isNotBlank() && entry.scopeEpoch >= 0 && entry.byteSize >= 0 && entry.createdAtEpochMs >= 0)
        require(entry.url.startsWith("blob:") && isHostBlob(entry.url.removePrefix("blob:"))) { "Blob URL has an invalid origin" }
        if (entry.byteSize > maxTotalBytes) {
            revokeObjectUrl(entry.url)
            return false
        }
        val evicted = synchronized(lock) {
            if (entry.url in entries) return false
            buildList {
                while (entries.size >= maxEntries || entry.byteSize > maxTotalBytes - totalBytes) {
                    val first = entries.values.first()
                    entries.remove(first.url)
                    totalBytes -= first.byteSize
                    add(first.url)
                }
                entries[entry.url] = entry
                totalBytes += entry.byteSize
            }
        }
        evicted.forEach(revokeObjectUrl)
        return true
    }

    fun removeFrame(frameId: String) = removeMatching { it.ownerFrameId == frameId }
    fun revokeEpoch(epoch: Long) = removeMatching { it.scopeEpoch == epoch }
    fun clearAll() = removeMatching { true }
    fun entries(): List<Entry> = synchronized(lock) { entries.values.toList() }

    private fun removeMatching(predicate: (Entry) -> Boolean) {
        val removed = synchronized(lock) {
            entries.values.filter(predicate).onEach { entries.remove(it.url); totalBytes -= it.byteSize }
        }
        removed.forEach { revokeObjectUrl(it.url) }
    }

    private fun isHostBlob(value: String): Boolean {
        val uri = parseUrl(value) ?: return false
        return WebViewNavigationPolicy.allowsMainFrame(value) && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath.matches(UUID_PATH)
    }

    private companion object {
        val UUID_PATH = Regex("/[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }
}
