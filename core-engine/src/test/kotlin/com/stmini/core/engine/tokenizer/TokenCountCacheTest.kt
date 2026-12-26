package com.stmini.core.engine.tokenizer

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TokenCountCacheTest {

    @Test
    fun `tracks hits, misses, LRU eviction order, and clear semantics`() {
        val cache = TokenCountCache(maxEntries = 3)

        assertNull(cache.get(TokenizerFamily.O200K_BASE, "a"))
        cache.put(TokenizerFamily.O200K_BASE, "a", 1)
        cache.put(TokenizerFamily.O200K_BASE, "b", 2)
        cache.put(TokenizerFamily.O200K_BASE, "c", 3)

        // Touch "a" so it becomes most recently used; "b" becomes least recently used
        assertEquals(1, cache.get(TokenizerFamily.O200K_BASE, "a"))

        // Inserting "d" must evict "b", keeping "a", "c", "d"
        cache.put(TokenizerFamily.O200K_BASE, "d", 4)
        assertNull(cache.get(TokenizerFamily.O200K_BASE, "b"))
        assertEquals(1, cache.get(TokenizerFamily.O200K_BASE, "a"))
        assertEquals(3, cache.get(TokenizerFamily.O200K_BASE, "c"))
        assertEquals(4, cache.get(TokenizerFamily.O200K_BASE, "d"))

        val stats = cache.stats()
        assertEquals(3, stats.size)
        assertEquals(3, stats.maxEntries)
        assertEquals(4L, stats.hits)
        assertEquals(2L, stats.misses)
        assertEquals(1L, stats.evictions)
        assertTrue(stats.hitRate > 0.6)

        cache.clear(resetStats = true)
        val cleared = cache.stats()
        assertEquals(0, cleared.size)
        assertEquals(0L, cleared.hits)
        assertEquals(0L, cleared.misses)
        assertEquals(0L, cleared.evictions)
        assertEquals(0.0, cleared.hitRate)
    }

    @Test
    fun `isolates entries by family and table version and handles long-text verification`() {
        val cache = TokenCountCache(maxEntries = 64)

        val longA = "START_" + "x".repeat(400) + "_END_A"
        val longB = "START_" + "x".repeat(400) + "_END_B"
        val longMidDiff = "START_" + "x".repeat(200) + "Y" + "x".repeat(199) + "_END_A"

        cache.put(TokenizerFamily.O200K_BASE, longA, 111)
        cache.put(TokenizerFamily.CL100K_BASE, longA, 222)
        cache.put(TokenizerFamily.O200K_BASE, longA, 333, tableVersion = 2L)

        assertEquals(111, cache.get(TokenizerFamily.O200K_BASE, longA))
        assertEquals(222, cache.get(TokenizerFamily.CL100K_BASE, longA))
        assertEquals(333, cache.get(TokenizerFamily.O200K_BASE, longA, tableVersion = 2L))
        assertNull(cache.get(TokenizerFamily.O200K_BASE, longB))
        assertNull(cache.get(TokenizerFamily.O200K_BASE, longMidDiff))

        // Invalidating one family preserves other families
        cache.invalidateFamily(TokenizerFamily.O200K_BASE)
        assertNull(cache.get(TokenizerFamily.O200K_BASE, longA))
        assertNull(cache.get(TokenizerFamily.O200K_BASE, longA, tableVersion = 2L))
        assertEquals(222, cache.get(TokenizerFamily.CL100K_BASE, longA))
    }

    @Test
    fun `rejects invalid capacity and remains thread-safe under concurrent access`() {
        assertThrows(IllegalArgumentException::class.java) { TokenCountCache(maxEntries = 0) }
        assertThrows(IllegalArgumentException::class.java) { TokenCountCache(maxEntries = -10) }

        val cache = TokenCountCache(maxEntries = 128)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { worker ->
                Callable {
                    for (i in 0 until 500) {
                        val text = "prompt-segment-${i % 64}-worker-${worker % 2}"
                        val value = cache.getOrPut(TokenizerFamily.O200K_BASE, text) { text.length }
                        assertEquals(text.length, value)
                    }
                    true
                }
            }
            val results = pool.invokeAll(tasks)
            for (future in results) {
                assertTrue(future.get())
            }
            assertTrue(cache.stats().size <= 128)
            assertTrue(cache.stats().hits > 0L)
        } finally {
            pool.shutdownNow()
        }
    }
}
