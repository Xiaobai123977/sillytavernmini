package com.stmini.core.engine.memory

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
            if (!triggered && !exact && evidence < 2) null else {
                val weighted = if (triggered) (score + 1.0) * triggerBoost else score
                if (weighted < minScore) null else ScoredRecall(atom, weighted)
            }
        }.sortedWith(compareByDescending<ScoredRecall> { it.lexicalScore }.thenBy { it.atom.id })
        return if (limit == null) results else results.take(limit)
    }

    fun rank(query: String, atoms: Iterable<RecallAtom>, vectors: Map<String, Double> = emptyMap(), topK: Int = 8, budgetChars: Int = 1000): List<ScoredRecall> {
        if (topK <= 0 || budgetChars <= 0 || query.isBlank()) return emptyList()
        val source = atoms.toList()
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
        for (always in source.filter { it.alwaysOn }.sortedBy { it.id }) {
            if (always.text.length <= remaining && selected.size < topK) {
                selected += ScoredRecall(always, Double.POSITIVE_INFINITY, fusedScore = Double.POSITIVE_INFINITY)
                remaining -= always.text.length
            }
        }
        for (row in candidates) {
            if (row.atom.alwaysOn || selected.size >= topK) continue
            if (row.atom.text.length <= remaining) {
                selected += row
                remaining -= row.atom.text.length
            }
        }
        return selected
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
        val first = trigger.codePointAt(0)
        val cjk = Character.UnicodeScript.of(first) in setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)
        return if (cjk) query.contains(trigger) else Regex("(^|[^\\p{L}\\p{N}])${Regex.escape(trigger)}($|[^\\p{L}\\p{N}])").containsMatchIn(query)
    }
}
