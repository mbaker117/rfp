package com.rfp.service.catalog

import org.slf4j.LoggerFactory

/**
 * Stage A5 of §4.2: deciding which product class a record belongs to.
 *
 * §8.1 puts class classification in the row whose **NEVER** column reads *"free-text class generation"*, and the
 * allowed mechanism is *"alias lookup (deterministic) → embedding similarity against class-centroid vectors
 * (top-3) → if margin < τ, one LLM call restricted to the top-10 candidate classes (selection-only)"*.
 *
 * Today the extraction prompt asks a model to name the class and the system creates whatever it says. That is
 * how a catalog ends up with "AC Motor", "Motor, AC", "A.C. Motors" and "Electric Motor (AC)" as four classes
 * that cannot be matched against each other. This resolver is the replacement.
 *
 * The structural guarantee is the one §0 rule 3 makes for products, applied to classes: **a model may only
 * return an id from a list it was given, and an id outside that list is rejected in code.** Hallucinating a
 * class becomes impossible rather than discouraged.
 *
 * Embedding similarity is the missing middle rung — it needs pgvector and an embedding model, neither of which
 * exists here yet — so this falls back to lexical candidate selection. That is a real gap and `docs/` names it;
 * what matters is that the *mechanism* is selection-only from today, because the doctrine violation is the
 * free-texting, not the ranking quality.
 */
class ClassResolver(
    /** Alias to class id, deterministic and checked first (§4.2 A5). Populated from `attribute_alias`. */
    private val aliases: Map<String, Long> = emptyMap(),
    /** The classes that exist. A record is assigned one of these or none. */
    private val classes: List<ClassCandidate> = emptyList(),
    /**
     * Asks a model to choose among candidates. Given null, the resolver stops after the deterministic rungs —
     * which is what a unit test and an offline import want.
     */
    private val selector: ClassSelector? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class ClassCandidate(val id: Long, val name: String, val attributeNames: List<String> = emptyList())

    /** What the resolver decided, and on what evidence. [classId] null means *no class*, never an invented one. */
    data class Resolution(
        val classId: Long?,
        val confidence: Float,
        val method: Method,
        /** The candidates that were considered, for the review UI and for debugging a bad assignment. */
        val considered: List<Long> = emptyList(),
    )

    enum class Method {
        /** An alias matched exactly. Deterministic, confidence 1.0. */
        ALIAS,
        /** The record's text matched one class far better than any other. */
        LEXICAL,
        /** A model chose from the shortlist. */
        SELECTED,
        /** Nothing matched well enough. The record goes to review unclassified. */
        UNRESOLVED,
    }

    fun resolve(productName: String, attributeNames: Collection<String> = emptyList()): Resolution {
        val normalized = normalize(productName)

        aliases[normalized]?.let { return Resolution(it, 1.0f, Method.ALIAS) }

        if (classes.isEmpty()) return Resolution(null, 0f, Method.UNRESOLVED)

        val ranked = classes
            .map { it to score(normalized, attributeNames, it) }
            .sortedByDescending { it.second }
            .take(TOP_N)

        val best = ranked.firstOrNull() ?: return Resolution(null, 0f, Method.UNRESOLVED)
        val runnerUp = ranked.getOrNull(1)?.second ?: 0.0

        // A clear winner needs no model. The margin is the point: two classes scoring alike means the text does
        // not distinguish them, which is exactly when a model's judgement is worth paying for.
        if (best.second >= CLEAR_WIN && best.second - runnerUp >= MARGIN) {
            return Resolution(best.first.id, best.second.toFloat().coerceAtMost(1f), Method.LEXICAL, ranked.map { it.first.id })
        }

        val shortlist = ranked.map { it.first }
        val chosen = selector?.select(productName, attributeNames.toList(), shortlist)

        // Rule 3, applied to classes: an id outside the shortlist is rejected in code. A model that invents an
        // id gets nothing, and the record goes to review rather than into a class that does not exist.
        if (chosen != null && shortlist.none { it.id == chosen }) {
            log.warn(
                "Class selector returned id {} which was not among the {} candidates offered; rejecting",
                chosen, shortlist.size,
            )
            return Resolution(null, 0f, Method.UNRESOLVED, shortlist.map { it.id })
        }

        return if (chosen != null) {
            Resolution(chosen, SELECTED_CONFIDENCE, Method.SELECTED, shortlist.map { it.id })
        } else {
            // Abstention is a legitimate answer and is not an error: §4.2 A7 would rather review a record than
            // publish it under a class nobody was sure of.
            Resolution(null, 0f, Method.UNRESOLVED, shortlist.map { it.id })
        }
    }

    /**
     * Lexical overlap between the record's words and the class's name and attribute names.
     *
     * Deliberately crude, and labelled as such: it is the stand-in for the embedding rung, which is what §4.2
     * actually calls for. Its job is to produce a *shortlist* good enough that the selection step sees the right
     * answer among ten, not to be the answer itself.
     */
    private fun score(normalizedName: String, attributeNames: Collection<String>, candidate: ClassCandidate): Double {
        val recordWords = words(normalizedName) + attributeNames.flatMap { words(normalize(it)) }
        if (recordWords.isEmpty()) return 0.0
        val classWords = words(normalize(candidate.name))
        if (classWords.isEmpty()) return 0.0

        val nameOverlap = classWords.count { it in recordWords }.toDouble() / classWords.size
        val attributeOverlap = if (candidate.attributeNames.isEmpty()) 0.0 else {
            candidate.attributeNames.count { attr -> attributeNames.any { it.equals(attr, ignoreCase = true) } }
                .toDouble() / candidate.attributeNames.size
        }
        // The class name carries most of the signal; shared attribute names break ties between near-synonyms.
        return nameOverlap * 0.8 + attributeOverlap * 0.2
    }

    private fun normalize(text: String) = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun words(text: String) = text.split(' ').filter { it.length > 2 }.toSet()

    private companion object {
        /** §4.2 A5 says ten. */
        const val TOP_N = 10
        const val CLEAR_WIN = 0.75
        const val MARGIN = 0.25
        /** A model's choice is plausible, not certain; §4.4 gates on class coverage and this feeds it. */
        const val SELECTED_CONFIDENCE = 0.75f
    }
}

/**
 * Chooses among candidate classes, or abstains.
 *
 * Returning an id not in [candidates] is a protocol violation that [ClassResolver] rejects, so an implementation
 * cannot widen the class set however it is prompted. Null means "none of these", which is a useful answer.
 */
fun interface ClassSelector {
    fun select(productName: String, attributeNames: List<String>, candidates: List<ClassResolver.ClassCandidate>): Long?
}
