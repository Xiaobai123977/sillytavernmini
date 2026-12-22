package com.stmini.app.webview

/** Tracks generated blob URLs and reports deterministic revocation candidates. */
class BlobUrlRegistry(private val maxEntries: Int = 32, private val maxTotalBytes: Long = 16L * 1024 * 1024) {
    init { require(maxEntries > 0 && maxTotalBytes > 0) }
    data class Registration(val accepted: Boolean, val evictedUrls: List<String>)
    private val entries = linkedMapOf<String, Long>()
    private var totalBytes = 0L

    @Synchronized
    fun register(url: String, bytes: Long): Registration {
        require(url.startsWith("blob:") && bytes >= 0)
        if (bytes > maxTotalBytes) return Registration(false, emptyList())
        entries.remove(url)?.let { totalBytes -= it }
        val evicted = mutableListOf<String>()
        while (entries.isNotEmpty() && (entries.size >= maxEntries || totalBytes + bytes > maxTotalBytes)) {
            val eldest = entries.entries.first()
            entries.remove(eldest.key)
            totalBytes -= eldest.value
            evicted += eldest.key
        }
        entries[url] = bytes
        totalBytes += bytes
        return Registration(true, evicted)
    }

    @Synchronized fun remove(url: String): Boolean = entries.remove(url)?.let { totalBytes -= it; true } ?: false
    @Synchronized fun urls(): List<String> = entries.keys.toList()
    @Synchronized fun totalBytes(): Long = totalBytes
}
