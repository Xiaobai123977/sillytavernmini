package com.stmini.core.engine.memory

import com.stmini.core.model.RerankConfig
import com.stmini.core.model.RerankScore
import com.stmini.core.model.RecallAtom
import kotlin.math.ln
import kotlin.math.max

data class ScoredRecall(val atom: RecallAtom, val lexicalScore: Double, val vectorScore: Double? = null, val fusedScore: Double = lexicalScore)

/** BASS-compatible BM25 lexical ranking and reciprocal-rank hybrid fusion. */
class RecallScorer(
    private val minScore: Double = 0.0,
    private val triggerBoost: Double = 3.0,
    private val minCosine: Double = 0.55,
    private val vectorWeight: Double = 0.4,
    private val fusionK: Int = 20,
) {
    private val stopWords = setOf("the", "a", "an", "is", "of", "in", "it", "i", "you", "to", "and", "we", "he", "she", "my", "me", "your", "that", "this", "for")

    fun lexical(query: String, atoms: Iterable<RecallAtom>, limit: Int? = null): List<ScoredRecall> {
        val queryText = query.lowercase()
        val terms = terms(queryText).toSet()
        val docs = atoms.toList()
        if (docs.isEmpty() || (limit != null && limit <= 0)) return emptyList()
        val frequencies = docs.associateWith { atom -> terms(atom.text.lowercase()).groupingBy { it }.eachCount() }
        val lengths = frequencies.values.map { it.values.sum() }
        val average = max(1.0, lengths.average())
        val results = docs.mapNotNull { atom ->
            val tf = frequencies.getValue(atom)
            var score = 0.0
            var evidence = 0
            terms.forEach { term ->
                val frequency = tf[term] ?: 0
                if (frequency > 0) {
                    evidence++
                    val containing = frequencies.values.count { term in it }
                    val idf = ln(1.0 + (docs.size - containing + 0.5) / (containing + 0.5))
                    score += idf * frequency * 2.2 / (frequency + 1.2 * (0.25 + 0.75 * tf.values.sum() / average))
                }
            }
            val triggered = atom.triggers.any { triggerMatches(queryText, it.trim().lowercase()) }
            val exact = terms.isNotEmpty() && tf.size == terms.size && terms.containsAll(tf.keys)
            if (!triggered && !exact && evidence < 1) null else {
                val weighted = if (triggered) (score + 1.0) * triggerBoost else score
                if (weighted < minScore) null else ScoredRecall(atom, weighted)
            }
        }.sortedWith(compareByDescending<ScoredRecall> { it.lexicalScore }.thenBy { it.atom.id })
        return if (limit == null) results else results.take(limit)
    }

    fun rank(query: String, atoms: Iterable<RecallAtom>, vectors: Map<String, Double> = emptyMap(), topK: Int = 8, budgetChars: Int = 1000): List<ScoredRecall> {
        if (topK <= 0) return emptyList()
        val source = atoms.toList()
        val alwaysOn = source.filter { it.alwaysOn }.sortedBy { it.id }
        val lexical = lexical(query, source.filterNot { it.alwaysOn }, null)
        val eligibleVectors = vectors.filterValues { it >= minCosine }.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
        val lexRanks = lexical.mapIndexed { index, row -> row.atom.id to index + 1 }.toMap()
        val vecRanks = eligibleVectors.mapIndexed { index, row -> row.key to index + 1 }.toMap()
        val byId = (lexical.map { it.atom } + source.filter { it.id in vecRanks }).associateBy { it.id }
        val hybrid = lexical.isNotEmpty() || eligibleVectors.isNotEmpty()
        val candidates = byId.values.map { atom ->
            val lexRank = lexRanks[atom.id]
            val vecRank = vecRanks[atom.id]
            val raw = if (hybrid && vectors.isNotEmpty())
                (lexRank?.let { (1.0 - vectorWeight) / (fusionK + it) } ?: 0.0) + (vecRank?.let { vectorWeight / (fusionK + it) } ?: 0.0)
            else lexical.firstOrNull { it.atom.id == atom.id }?.lexicalScore ?: 0.0
            ScoredRecall(atom, lexical.firstOrNull { it.atom.id == atom.id }?.lexicalScore ?: 0.0, vectors[atom.id], raw)
        }.sortedWith(compareByDescending<ScoredRecall> { it.fusedScore }.thenBy { it.atom.id })
        val selected = mutableListOf<ScoredRecall>()
        var remaining = budgetChars
        for (always in alwaysOn) {
            if (selected.size < topK) {
                selected += ScoredRecall(always, Double.POSITIVE_INFINITY, fusedScore = Double.POSITIVE_INFINITY)
                remaining = (remaining - always.text.length).coerceAtLeast(0)
            }
        }
        if (query.isBlank() || budgetChars <= 0) return selected
        for (row in candidates) {
            if (row.atom.alwaysOn || selected.size >= topK) continue
            if (row.atom.text.length <= remaining) {
                selected += row
                remaining -= row.atom.text.length
            }
        }
        return selected
    }

    /**
     * Blends lexical/RRF fused scores with cross-encoder rerank scores. `rerankScores` are indexed
     * by atom id (already mapped from document positions). alwaysOn atoms keep their absolute
     * priority and character-budget trimming semantics; atoms missing a rerank score fall back to
     * their original fused score scaled by (1 - blendWeight).
     */
    fun blendWithRerank(
        ranked: List<ScoredRecall>,
        rerankScores: Map<String, Double>,
        config: RerankConfig,
        topK: Int = 8,
        budgetChars: Int = 1000,
    ): List<ScoredRecall> {
        if (ranked.isEmpty() || !config.enabled || rerankScores.isEmpty() || config.blendWeight <= 0.0) return ranked
        val weight = config.blendWeight.coerceIn(0.0, 1.0)
        val selected = mutableListOf<ScoredRecall>()
        var remaining = budgetChars
        for (row in ranked) {
            if (!row.atom.alwaysOn || selected.size >= topK) continue
            selected += ScoredRecall(row.atom, row.lexicalScore, row.vectorScore, Double.POSITIVE_INFINITY)
            remaining = (remaining - row.atom.text.length).coerceAtLeast(0)
        }
        val blended = ranked.filterNot { it.atom.alwaysOn }.map { row ->
            val rerank = rerankScores[row.atom.id]
            val fused = if (rerank == null) row.fusedScore * (1.0 - weight)
            else row.fusedScore * (1.0 - weight) + normalize(rerank) * weight
            ScoredRecall(row.atom, row.lexicalScore, row.vectorScore, fused)
        }.sortedWith(compareByDescending<ScoredRecall> { it.fusedScore }.thenBy { it.atom.id })
        for (row in blended) {
            if (selected.size >= topK) break
            if (row.atom.text.length > remaining) continue
            selected += row
            remaining -= row.atom.text.length
        }
        return selected
    }

    private fun normalize(score: Double): Double = when {
        score !in 0.0..1.0 -> score.coerceIn(0.0, 10.0) / 10.0
        else -> score
    }

    private fun terms(text: String): List<String> {
        val runs = Regex("[\\p{L}\\p{N}]+")
        val out = mutableListOf<String>()
        for (match in runs.findAll(text)) {
            val word = match.value
            val points = word.codePoints().toArray()
            val cjk = points.all { cp -> Character.UnicodeScript.of(cp) in setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL) }
            if (!cjk) { if (word !in stopWords) out += word; continue }
            if (points.size == 1) out += word
            for (i in 1 until points.size) out += String(Character.toChars(points[i - 1])) + String(Character.toChars(points[i]))
        }
        return out
    }

    private fun triggerMatches(query: String, trigger: String): Boolean {
        if (trigger.isEmpty()) return false
        return query.contains(trigger)
    }
}
