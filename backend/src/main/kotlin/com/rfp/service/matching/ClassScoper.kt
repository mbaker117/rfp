package com.rfp.service.matching

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.TenderLine
import com.rfp.repository.ProductClassRepository
import com.rfp.service.LlmService
import com.rfp.service.catalog.ClassMatcher
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/** The classes to search, and whether anybody vouches for them. An uncertain line is never called matched (§6.1). */
data class ClassScope(val classIds: List<Long>, val certain: Boolean, /** Null when nobody recorded it. */ val confidence: Double? = null,
    /** A person said so, and no search looks past it. */ val confirmed: Boolean = false)

/**
 * M0 of §6.1: which kind of product a line asks for, when reading the tender did not settle it.
 *
 * A name a person confirmed decides at once ([MatchAliasService], `class_alias`). Otherwise a model chooses from a short list and may choose none; it can
 * never name a class of its own. The list comes from the catalog: the classes of the products whose words fit the
 * line best, and the nearest class centroids when an embedding server is configured.
 */
@Service
open class ClassScoper(
    private val classRepo: ProductClassRepository,
    private val classMatcher: ClassMatcher,
    private val retriever: ProductRetriever,
    private val llm: LlmService,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper()

    open fun scope(tenantId: UUID, supplierIds: List<Long>, line: TenderLine, text: String, attributeNames: Collection<String>, confirmed: Long? = null): ClassScope {
        val read = line.productClass?.id
        if (read != null && line.reviewedAt != null) return ClassScope(listOf(read), certain = true, confidence = 1.0, confirmed = true)
        // People's words come before the model's reading, however sure it was: they are often a correction of it.
        (confirmed ?: classMatcher.confirmedClass(text))?.let { return ClassScope(listOf(it), certain = true, confidence = 1.0, confirmed = true) }
        val confidence = stated(line)
        if (read != null && (confidence ?: 1.0) >= CERTAIN) return ClassScope(listOf(read), certain = true, confidence = confidence)

        val hits = retriever.search(tenantId, supplierIds, text)
        val byWords = classRepo.classesOf(hits).associate { (it[0] as Number).toLong() to (it[1] as Number).toLong() }.let { classOf -> hits.mapNotNull(classOf::get).distinct() }
        val ranked = ProductRetriever.fuse(listOf(byWords, classMatcher.nearest(text))).entries.sortedWith(compareByDescending<Map.Entry<Long, Double>> { it.value }.thenBy { it.key }).map { it.key }
        val shortlist = (listOfNotNull(read) + ranked).distinct().take(SHORTLIST)
        if (shortlist.isEmpty()) return ClassScope(emptyList(), certain = false, confidence = 0.0)

        val names = classRepo.findAllById(shortlist).associate { it.id to it.name }
        val offered = shortlist.filter { it in names }
        val chosen = try {
            llm.selectClass(text, attributeNames.toList(), offered.map(names::getValue))?.let(offered::getOrNull)
        } catch (e: Exception) {
            log.warn("No model could choose a class for line {}: {}", line.lineNo, e.message)
            null
        }
        return when {
            // Two readings that differ are both searched: the wrong one costs a few products to compare.
            chosen != null -> ClassScope(listOfNotNull(chosen, read).distinct(), certain = true, confidence = CHOSEN)
            else -> ClassScope(listOfNotNull(read), certain = false, confidence = 0.0)
        }
    }

    /** How sure the reading of the tender was; null for a line from before that was recorded, which is trusted. */
    private fun stated(line: TenderLine): Double? =
        line.extracted?.let(mapper::readTree)?.path("class_guess")?.path("confidence")?.takeIf { it.isNumber }?.asDouble()

    private companion object {
        const val SHORTLIST = 10
        const val CERTAIN = 0.7
        /** A model chose from a list. That beats no answer and is not a reading of the tender. */
        const val CHOSEN = 0.8
    }
}
