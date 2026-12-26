package com.stmini.core.engine.memory

import com.stmini.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/**
 * Offline deterministic heuristic query rewriter. Extracts CJK bigrams/unigrams and Latin salient
 * terms, strips markdown/HTML/boilerplate, and enriches short queries from recent context.
 */
class HeuristicMemoryQueryRewriter : MemoryQueryRewriter {
    override suspend fun rewrite(query: String, recentContext: String, config: QueryRewriteConfig): String {
        if (!config.enabled || query.isBlank()) return query
        val maxTerms = config.maxExpandedTerms.coerceAtLeast(1)
        val cleaned = stripBoilerplate(query)
        val baseTerms = salientTerms(cleaned, maxTerms)
        if (baseTerms.isEmpty()) return query.trim()
        val terms = LinkedHashSet(baseTerms)
        if (cleaned.length < SHORT_QUERY_THRESHOLD && recentContext.isNotBlank()) {
            val contextTerms = salientTerms(stripBoilerplate(recentContext), maxTerms)
            for (term in contextTerms) {
                if (terms.size >= maxTerms) break
                terms += term
            }
        }
        return terms.joinToString(" ")
    }

    private fun stripBoilerplate(text: String): String {
        var out = text
        for (line in out.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#") || trimmed.startsWith(">") || trimmed.startsWith("```")) {
                out = out.replace(line, " ")
            }
        }
        val builder = StringBuilder(out.length)
        var skippingTag = false
        for (ch in out) {
            when {
                ch == '<' -> skippingTag = true
                ch == '>' -> skippingTag = false
                skippingTag -> Unit
                else -> builder.append(ch)
            }
        }
        return builder.toString().replace(BRACKET_TEMPLATE, " ").replace(WHITESPACE_RUN, " ").trim()
    }

    private fun salientTerms(text: String, maxTerms: Int): List<String> {
        if (text.isBlank()) return emptyList()
        val terms = LinkedHashSet<String>()
        for (match in WORD_RUN.findAll(text)) {
            val word = match.value
            val codePoints = word.codePoints().toArray()
            val hasCjk = codePoints.any { isCjk(it) }
            if (!hasCjk) {
                if (word.length >= MIN_LATIN_LENGTH && word.lowercase() !in STOP_WORDS) terms += word.lowercase()
                continue
            }
            val cjkChars = codePoints.filter { isCjk(it) }.map { String(Character.toChars(it)) }
            if (cjkChars.size == 1) {
                terms += cjkChars.single()
            } else {
                for (i in 1 until cjkChars.size) terms += cjkChars[i - 1] + cjkChars[i]
            }
            if (terms.size >= maxTerms) break
        }
        return terms.take(maxTerms)
    }

    private fun isCjk(codePoint: Int): Boolean {
        val script = Character.UnicodeScript.of(codePoint)
        return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA ||
            script == Character.UnicodeScript.KATAKANA || script == Character.UnicodeScript.HANGUL
    }

    companion object {
        private const val SHORT_QUERY_THRESHOLD = 6
        private const val MIN_LATIN_LENGTH = 2
        private val STOP_WORDS = setOf(
            "the", "a", "an", "is", "are", "was", "of", "in", "on", "it", "i", "you", "to", "and", "we",
            "he", "she", "my", "me", "your", "that", "this", "for", "what", "who", "how", "do", "does",
            "did", "with", "about", "的", "了", "吗", "呢", "吧", "啊", "是", "在", "我", "你", "他", "她",
        )
        private val WORD_RUN = Regex("[\\p{L}\\p{N}]+")
        private val BRACKET_TEMPLATE = Regex("\\{\\{[^}]*\\}")
        private val WHITESPACE_RUN = Regex("\\s+")
    }
}

/** Maps distilled recall atoms back to their chat floors (messages) for inline summary bars. */
object FloorSummaryMapper {
    /**
     * Groups atoms by their source floor. Resolution order: explicit `sourceMessageId` in `extra`,
     * then `floor` / `messageId` / `message_id` markers in `extra`, then falls back to prefix
     * matching of atom ids (`floor-<messageId>-...`). Only atoms of the requested chat are mapped.
     */
    fun buildFloorSummaries(chatId: String, atoms: List<RecallAtom>, clock: () -> Long = System::currentTimeMillis): List<FloorInlineSummary> {
        if (chatId.isBlank() || atoms.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<RecallAtom>>()
        for (atom in atoms) {
            if (!belongsToChat(chatId, atom)) continue
            val messageId = resolveMessageId(atom) ?: continue
            grouped.getOrPut(messageId) { mutableListOf() }.add(atom)
        }
        return grouped.entries.mapIndexed { index, (messageId, group) ->
            val ordered = group.sortedBy { it.id }
            val summary = ordered.joinToString("；") { it.text.trim() }.take(MAX_SUMMARY_CHARS)
            FloorInlineSummary(
                chatId = chatId,
                messageId = messageId,
                floorIndex = index,
                summaryText = summary,
                atomIds = ordered.map { it.id },
                entities = MemoryEntityExtractor.extract(ordered).values.flatten(),
                updatedAtEpochMs = clock().coerceAtLeast(0L),
            )
        }.sortedBy { it.messageId }
    }

    private fun belongsToChat(chatId: String, atom: RecallAtom): Boolean = when (atom.scopeKind) {
        MemoryScopeKind.CHAT -> atom.scopeId == chatId
        else -> true
    }

    private fun resolveMessageId(atom: RecallAtom): String? {
        val extra = atom.extra.root as? JsonObject ?: return idFallback(atom)
        val direct = extra["sourceMessageId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (direct != null) return direct
        for (key in listOf("floor", "messageId", "message_id")) {
            val value = extra[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            if (value != null) return value
        }
        return idFallback(atom)
    }

    private fun idFallback(atom: RecallAtom): String? {
        val prefix = "floor-"
        if (!atom.id.startsWith(prefix)) return null
        val rest = atom.id.removePrefix(prefix)
        val separator = rest.indexOf('-')
        val candidate = if (separator > 0) rest.substring(0, separator) else rest
        return candidate.takeIf { it.isNotEmpty() }
    }

    private const val MAX_SUMMARY_CHARS = 400
}

/** Lightweight bilingual structured entity extraction over distilled atoms. ICU4C regex safe. */
object MemoryEntityExtractor {
    /**
     * Parses explicit markers (时间:/物品:/场景:/关系:/NPC: or English equivalents) and JSON `extra`
     * fields into TIME / ITEM / SCENE / NPC_RELATION buckets, with deterministic deduplication.
     */
    fun extract(atoms: List<RecallAtom>): Map<MemoryEntityCategory, List<MemoryStructuredEntity>> {
        val buckets = LinkedHashMap<MemoryEntityCategory, LinkedHashMap<String, MemoryStructuredEntity>>()
        for (category in MemoryEntityCategory.entries) buckets[category] = LinkedHashMap()
        for (atom in atoms) {
            extractFromExtra(atom, buckets)
            extractFromText(atom, buckets)
        }
        return buckets.entries.associate { (category, entities) -> category to entities.values.toList() }
    }

    private fun extractFromExtra(atom: RecallAtom, buckets: MutableMap<MemoryEntityCategory, LinkedHashMap<String, MemoryStructuredEntity>>) {
        val extra = atom.extra.root as? JsonObject ?: return
        for ((key, category) in EXTRA_KEYS) {
            val value = extra[key] ?: continue
            when (value) {
                is JsonPrimitive -> addEntity(buckets, category, value.contentOrNull?.trim().orEmpty(), atom.id)
                is JsonArray -> value.forEach { item ->
                    val text = (item as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    addEntity(buckets, category, text, atom.id)
                }
                else -> Unit
            }
        }
    }

    private fun extractFromText(atom: RecallAtom, buckets: MutableMap<MemoryEntityCategory, LinkedHashMap<String, MemoryStructuredEntity>>) {
        for (line in atom.text.split('\n', '；', ';')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            for ((marker, category) in MARKERS) {
                val index = trimmed.indexOf(marker)
                if (index < 0) continue
                val rest = trimmed.substring(index + marker.length).trimStart(':', '：', ' ', '\t')
                val value = rest.takeWhile { it != '，' && it != ',' && it != '。' && it != '.' && it != '；' && it != ';' && it != '\n' }.trim()
                if (value.isNotEmpty()) addEntity(buckets, category, value, atom.id)
            }
        }
    }

    private fun addEntity(
        buckets: MutableMap<MemoryEntityCategory, LinkedHashMap<String, MemoryStructuredEntity>>,
        category: MemoryEntityCategory,
        rawName: String,
        atomId: String,
    ) {
        val name = rawName.trim().trim('"', '\'', '「', '」').trim()
        if (name.isEmpty() || name.length > MAX_ENTITY_LENGTH) return
        val bucket = buckets.getValue(category)
        val existing = bucket[name]
        bucket[name] = if (existing == null) {
            MemoryStructuredEntity(category, name, "", listOf(atomId))
        } else {
            val merged = LinkedHashSet(existing.sourceAtomIds)
            merged += atomId
            MemoryStructuredEntity(category, name, existing.detail, merged.toList())
        }
    }

    private val MARKERS: List<Pair<String, MemoryEntityCategory>> = listOf(
        "时间" to MemoryEntityCategory.TIME,
        "日期" to MemoryEntityCategory.TIME,
        "物品" to MemoryEntityCategory.ITEM,
        "获得" to MemoryEntityCategory.ITEM,
        "场景" to MemoryEntityCategory.SCENE,
        "地点" to MemoryEntityCategory.SCENE,
        "关系" to MemoryEntityCategory.NPC_RELATION,
        "NPC" to MemoryEntityCategory.NPC_RELATION,
        "时间:" to MemoryEntityCategory.TIME,
        "item" to MemoryEntityCategory.ITEM,
        "scene" to MemoryEntityCategory.SCENE,
        "relation" to MemoryEntityCategory.NPC_RELATION,
        "time" to MemoryEntityCategory.TIME,
    )

    private val EXTRA_KEYS: List<Pair<String, MemoryEntityCategory>> = listOf(
        "time" to MemoryEntityCategory.TIME,
        "时间" to MemoryEntityCategory.TIME,
        "item" to MemoryEntityCategory.ITEM,
        "items" to MemoryEntityCategory.ITEM,
        "物品" to MemoryEntityCategory.ITEM,
        "scene" to MemoryEntityCategory.SCENE,
        "场景" to MemoryEntityCategory.SCENE,
        "npc" to MemoryEntityCategory.NPC_RELATION,
        "关系" to MemoryEntityCategory.NPC_RELATION,
        "relation" to MemoryEntityCategory.NPC_RELATION,
    )

    private const val MAX_ENTITY_LENGTH = 64
}

/**
 * Sequential bounded-batch engine for backfilling floor summaries. Distillation itself is delegated
 * to a caller-supplied per-window hook; the engine only handles windowing, progress, cancellation
 * and failure accounting so durable memory never depends on this path succeeding.
 */
class BatchBackfillEngine(
    private val distillWindow: suspend (window: List<Pair<String, String>>, forceReDistill: Boolean) -> List<String>,
) {
    suspend fun run(
        chatId: String,
        messages: List<Pair<String, String>>,
        batchSize: Int = 6,
        forceReDistill: Boolean = false,
        alreadyDistilled: suspend (String) -> Boolean = { false },
        onProgress: suspend (BatchBackfillProgress) -> Unit = {},
    ): BatchBackfillResult {
        val size = batchSize.coerceIn(1, 64)
        val windows = messages.chunked(size)
        val progress = BatchBackfillProgress(windows.size, 0, 0, 0, 0)
        var completed = 0
        var created = 0
        var skipped = 0
        var failed = 0
        for (window in windows) {
            if (!forceReDistill) {
                val pending = window.filterNot { alreadyDistilled(it.first) }
                skipped += window.size - pending.size
                if (pending.isEmpty()) {
                    completed += 1
                    onProgress(progress.copy(completedBatches = completed, skippedMessages = skipped))
                    continue
                }
            }
            try {
                val atomIds = distillWindow(window, forceReDistill)
                created += atomIds.size
                completed += 1
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed += 1
            }
            onProgress(progress.copy(completedBatches = completed, atomsCreated = created, skippedMessages = skipped, failedBatches = failed))
        }
        return BatchBackfillResult(windows.size, completed, created, skipped, failed)
    }
}
