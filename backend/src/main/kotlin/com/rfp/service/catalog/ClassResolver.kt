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
 * The middle rung is [similarity], a ranking by embedding that [ClassMatcher] supplies. Without one, for instance
 * when no embedding server is configured, candidates are ranked by shared words instead.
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
    /** Ranks the classes by embedding similarity, best first; null or an empty answer means the lexical ranking is used. */
    private val similarity: ClassSimilarity? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Cosine similarity of a record to one class's centroid. */
    data class ClassScore(val classId: Long, val score: Double)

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
        /** The record is close to one class's centroid and clearly less close to every other. */
        EMBEDDING,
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

        val byId = classes.associateBy { it.id }
        val similar = similarity?.rank(productName).orEmpty().filter { it.classId in byId }
        if (similar.isNotEmpty()) {
            val top = similar.first()
            val margin = top.score - (similar.getOrNull(1)?.score ?: 0.0)
            val shortlist = similar.take(TOP_N).map { byId.getValue(it.classId) }
            // Both are needed. The margin says which class is nearest, but the nearest of a set that lacks the right
            // class is still wrong, and the floor is what notices that.
            if (top.score >= SIMILARITY_FLOOR && margin >= SIMILARITY_MARGIN) {
                return Resolution(top.classId, top.score.toFloat().coerceIn(0f, 1f), Method.EMBEDDING, shortlist.map { it.id })
            }
            return select(productName, attributeNames, shortlist)
        }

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

        return select(productName, attributeNames, ranked.map { it.first })
    }

    /** The last rung: a model chooses from [shortlist] or abstains. */
    private fun select(productName: String, attributeNames: Collection<String>, shortlist: List<ClassCandidate>): Resolution {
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

    private fun words(text: String) = text.split(' ').filter { it.length > 2 }.toSet()

    companion object {
        /** The form names are compared and aliases stored in: lower case, words separated by single spaces. */
        fun normalize(text: String) = text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        /** §4.2 A5 says ten. */
        private const val TOP_N = 10
        private const val CLEAR_WIN = 0.75
        private const val MARGIN = 0.25
        /**
         * How close and how clear a match has to be for no model to be asked. Deliberately near certainty, because the
         * mistakes are not equal: a needless class can be merged later, while products filed into the wrong one are
         * compared by its rules from then on. Measured on a real 183-class catalog with one class removed at a time,
         * similarity alone is confidently wrong about close relatives such as start and run capacitors.
         */
        const val SIMILARITY_FLOOR = 0.95
        const val SIMILARITY_MARGIN = 0.03
        /** A model's choice is plausible, not certain; §4.4 gates on class coverage and this feeds it. */
        private const val SELECTED_CONFIDENCE = 0.75f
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

/** Ranks the known classes by how close a record is to each, best first. Null when it cannot tell. */
fun interface ClassSimilarity {
    fun rank(productName: String): List<ClassResolver.ClassScore>?
}
