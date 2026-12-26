package com.stmini.core.engine.tokenizer

/**
 * Thread-safe bounded LRU cache for token counts.
 *
 * Keys combine `(TokenizerFamily, tableVersion, textLength, stable64BitHash)` with collision-safe
 * verification:
 * - Short texts (`<= 256` chars) verify exact string equality.
 * - Long texts (`> 256` chars) verify an independent secondary 64-bit hash plus exact 16-char
 *   prefix and suffix samples without retaining large prompt payloads in memory.
 */
class TokenCountCache(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1, got $maxEntries" }
    }

    data class CacheStats(
        val size: Int,
        val maxEntries: Int,
        val hits: Long,
        val misses: Long,
        val evictions: Long,
    ) {
        val hitRate: Double
            get() {
                val total = hits + misses
                return if (total == 0L) 0.0 else hits.toDouble() / total.toDouble()
            }
    }

    private data class CacheKey(
        val family: TokenizerFamily,
        val tableVersion: Long,
        val textLength: Int,
        val primaryHash: Long,
    )

    private data class CacheEntry(
        val tokenCount: Int,
        val exactText: String?,
        val secondaryHash: Long,
        val prefixSample: String?,
        val suffixSample: String?,
    ) {
        fun matches(text: String, computedSecondaryHash: Long): Boolean {
            if (exactText != null) {
                return exactText == text
            }
            if (secondaryHash != computedSecondaryHash) return false
            val prefix = prefixSample ?: return false
            val suffix = suffixSample ?: return false
            return text.startsWith(prefix) && text.endsWith(suffix)
        }
    }

    private val lock = Any()
    private var hits: Long = 0L
    private var misses: Long = 0L
    private var evictions: Long = 0L

    private val lru = object : LinkedHashMap<CacheKey, CacheEntry>(
        minOf(maxEntries, 256),
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean {
            val shouldEvict = size > maxEntries
            if (shouldEvict) {
                evictions++
            }
            return shouldEvict
        }
    }

    /** Looks up a cached token count for [text] under [family] and [tableVersion], or returns `null`. */
    fun get(family: TokenizerFamily, text: String, tableVersion: Long = 0L): Int? {
        val key = makeKey(family, text, tableVersion)
        val secondary = if (text.length > SHORT_TEXT_THRESHOLD) secondaryHash64(text) else 0L
        synchronized(lock) {
            val entry = lru[key]
            if (entry != null && entry.matches(text, secondary)) {
                hits++
                return entry.tokenCount
            }
            misses++
            return null
        }
    }

    /** Stores [tokenCount] for [text] under [family] and [tableVersion]. */
    fun put(family: TokenizerFamily, text: String, tokenCount: Int, tableVersion: Long = 0L) {
        val key = makeKey(family, text, tableVersion)
        val entry = makeEntry(text, tokenCount)
        synchronized(lock) {
            lru[key] = entry
        }
    }

    /**
     * Returns the cached count if present; otherwise invokes [compute] outside the cache lock
     * and caches the result.
     */
    inline fun getOrPut(
        family: TokenizerFamily,
        text: String,
        tableVersion: Long = 0L,
        compute: () -> Int,
    ): Int {
        get(family, text, tableVersion)?.let { return it }
        val computed = compute()
        put(family, text, computed, tableVersion)
        return computed
    }

    /** Removes all cached entries belonging to [family]. */
    fun invalidateFamily(family: TokenizerFamily) {
        synchronized(lock) {
            val iter = lru.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.family == family) {
                    iter.remove()
                }
            }
        }
    }

    /** Empties the cache and optionally resets hit/miss counters. */
    fun clear(resetStats: Boolean = false) {
        synchronized(lock) {
            lru.clear()
            if (resetStats) {
                hits = 0L
                misses = 0L
                evictions = 0L
            }
        }
    }

    /** Returns a point-in-time snapshot of cache occupancy and hit rate statistics. */
    fun stats(): CacheStats = synchronized(lock) {
        CacheStats(
            size = lru.size,
            maxEntries = maxEntries,
            hits = hits,
            misses = misses,
            evictions = evictions,
        )
    }

    private fun makeKey(family: TokenizerFamily, text: String, tableVersion: Long): CacheKey =
        CacheKey(
            family = family,
            tableVersion = tableVersion,
            textLength = text.length,
            primaryHash = fnv1a64(text),
        )

    private fun makeEntry(text: String, tokenCount: Int): CacheEntry {
        return if (text.length <= SHORT_TEXT_THRESHOLD) {
            CacheEntry(
                tokenCount = tokenCount,
                exactText = text,
                secondaryHash = 0L,
                prefixSample = null,
                suffixSample = null,
            )
        } else {
            CacheEntry(
                tokenCount = tokenCount,
                exactText = null,
                secondaryHash = secondaryHash64(text),
                prefixSample = text.substring(0, EDGE_SAMPLE_CHARS),
                suffixSample = text.substring(text.length - EDGE_SAMPLE_CHARS),
            )
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 2048
        internal const val SHORT_TEXT_THRESHOLD: Int = 256
        internal const val EDGE_SAMPLE_CHARS: Int = 16

        /** Deterministic 64-bit FNV-1a hash over UTF-16 code units. */
        internal fun fnv1a64(text: String): Long {
            var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325UL
            val prime = 0x100000001b3L
            for (i in 0 until text.length) {
                val ch = text[i].code
                hash = hash xor (ch and 0xFF).toLong()
                hash *= prime
                hash = hash xor ((ch ushr 8) and 0xFF).toLong()
                hash *= prime
            }
            return hash
        }

        /** Independent 64-bit mixing hash (SplitMix-seeded polynomial) for long-text collision guard. */
        internal fun secondaryHash64(text: String): Long {
            var h = 0x9e3779b97f4a7c15uL.toLong() xor text.length.toLong()
            val mult = -0x61c8864680b583ebL
            for (i in 0 until text.length) {
                h = (h xor (text[i].code.toLong() + 0x9e3779b9L + (i.toLong() shl 6))) * mult
                h = h xor (h ushr 29)
            }
            h = (h xor (h ushr 30)) * -0x40a7b892e31b1a47L
            h = (h xor (h ushr 27)) * -0x6b2fb644ecceee15L
            return h xor (h ushr 31)
        }
    }
}
