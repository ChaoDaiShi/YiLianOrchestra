package com.yilian.orchestra

import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale
import kotlin.math.ln

internal fun availablePersonalMemory(record: PersonalRecord, expiresOn: LocalDate?, today: LocalDate): Boolean =
    record.kind == PersonalRecordKind.Memory && record.active && (expiresOn == null || !expiresOn.isBefore(today))

internal data class PersonalMemoryHit(val record: PersonalRecord, val terms: List<String>, val cosine: Double?)

internal class PersonalMemoryIndex(
    records: List<PersonalRecord>,
    expirations: Map<String, LocalDate>,
    today: LocalDate,
    private val embeddings: ChineseGlove? = null,
) {
    private val memories = records.filter { availablePersonalMemory(it, expirations[it.id], today) }
    private val lexical: Bm25
    private val vectors: List<FloatArray?>?
    val modelVersion: String? get() = embeddings?.version

    init {
        val texts = memories.map { (listOf(it.content) + it.keywords).joinToString(" ") }
        lexical = Bm25(texts)
        vectors = embeddings?.let { model -> texts.map(model::embed) }
    }

    fun search(query: String, limit: Int = 8): List<PersonalMemoryHit> {
        val rankedWords = lexical.rank(query)
        val semantic = embeddings?.embed(query)?.let { needle ->
            vectors.orEmpty().mapIndexedNotNull { index, vector ->
                vector?.let { values ->
                    val cosine = needle.indices.sumOf { needle[it].toDouble() * values[it] }.coerceIn(-1.0, 1.0)
                    if (cosine >= 0.30) index to cosine else null
                }
            }.sortedByDescending { it.second }
        }.orEmpty()
        val ranks = mutableMapOf<Int, Double>()
        rankedWords.forEachIndexed { rank, item -> ranks[item.index] = 1.0 / (61 + rank) }
        semantic.forEachIndexed { rank, item -> ranks[item.first] = (ranks[item.first] ?: 0.0) + 1.0 / (61 + rank) }
        val wordsByIndex = rankedWords.associateBy(Bm25.Match::index)
        val cosineByIndex = semantic.toMap()
        return ranks.entries.sortedWith(compareByDescending<Map.Entry<Int, Double>> { it.value }.thenBy { it.key })
            .take(limit).map { (index, _) ->
                PersonalMemoryHit(memories[index], wordsByIndex[index]?.terms.orEmpty(), cosineByIndex[index])
            }
    }
}

internal data class PersonalSuggestionEvidence(val record: PersonalRecord, val terms: List<String>)
internal data class PersonalEvidenceSuggestion(val target: PersonalTarget, val evidence: List<PersonalSuggestionEvidence>)

internal fun personalEvidenceSuggestions(
    context: String,
    records: List<PersonalRecord>,
    limit: Int = 3,
): List<PersonalEvidenceSuggestion> {
    val active = records.filter(PersonalRecord::active)
    val blocked = active.filter { it.kind == PersonalRecordKind.Rule }.mapNotNull(PersonalRecord::target).toSet()
    if (PersonalTarget.All in blocked) return emptyList()
    val eligible = active.filter {
        it.kind in listOf(PersonalRecordKind.Goal, PersonalRecordKind.Preference) &&
            it.target != null && it.target != PersonalTarget.All && it.target !in blocked
    }
    val matches = Bm25(eligible.map(PersonalRecord::content)).rank(context)
    return matches.groupBy { requireNotNull(eligible[it.index].target) }.entries
        .filter { (_, evidence) -> evidence.any { eligible[it.index].kind == PersonalRecordKind.Goal } }
        .sortedWith(compareByDescending<Map.Entry<PersonalTarget, List<Bm25.Match>>> { (_, evidence) ->
            evidence.count { eligible[it.index].kind == PersonalRecordKind.Goal }
        }.thenByDescending { (_, evidence) -> evidence.sumOf(Bm25.Match::score) }.thenBy { it.key.ordinal })
        .take(limit).map { (target, evidence) ->
            PersonalEvidenceSuggestion(target, evidence.sortedByDescending {
                eligible[it.index].kind == PersonalRecordKind.Goal
            }.take(3).map {
                PersonalSuggestionEvidence(eligible[it.index], it.terms)
            })
        }
}

private class Bm25(texts: List<String>) {
    data class Match(val index: Int, val score: Double, val terms: List<String>)
    private val documents = texts.map { searchTerms(it).groupingBy { term -> term }.eachCount() }
    private val lengths = documents.map { it.values.sum() }
    private val meanLength = lengths.average().takeIf { it > 0.0 } ?: 1.0
    private val frequencies = documents.flatMap { it.keys }.groupingBy { it }.eachCount()

    fun rank(query: String): List<Match> {
        val terms = searchTerms(query).distinct()
        return documents.mapIndexedNotNull { index, document ->
            val matched = terms.filter { it in document }
            if (matched.isEmpty()) return@mapIndexedNotNull null
            val normalized = 1.2 * (0.25 + 0.75 * lengths[index] / meanLength)
            val score = matched.sumOf { term ->
                val bearing = frequencies.getValue(term)
                val idf = ln(1.0 + (documents.size - bearing + 0.5) / (bearing + 0.5))
                val count = document.getValue(term)
                idf * count * 2.2 / (count + normalized)
            }
            Match(index, score, matched)
        }.sortedByDescending(Match::score)
    }
}

private val tokenPattern = Regex("""\p{IsHan}+|[\p{L}\p{N}&&[^\p{IsHan}]]+""")

private fun searchTerms(text: String): List<String> = buildList {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    tokenPattern.findAll(normalized).forEach { match ->
        val term = match.value
        if (Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN) {
            val characters = term.codePoints().toArray().map { String(Character.toChars(it)) }
            addAll(characters)
            characters.zipWithNext { left, right -> left + right }.forEach(::add)
        } else add(term)
    }
}
