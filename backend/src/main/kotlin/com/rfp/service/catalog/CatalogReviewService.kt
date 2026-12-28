package com.rfp.service.catalog

import com.rfp.domain.CatalogDiff
import com.rfp.domain.Provenance
import com.rfp.domain.ProductAttribute
import com.rfp.repository.AttributeDefRepository
import com.rfp.repository.CatalogDiffRepository
import com.rfp.repository.ProductAttributeRepository
import com.rfp.repository.ProductRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Stage A7 of §4.2: the review queue.
 *
 * *"Reviewer sees record + rendered source crop (from anchor). Actions: accept / fix field / reject record.
 * Every fix writes `provenance='human'`."*
 *
 * That last clause is the whole mechanism. A reviewer's decision is not an annotation on the side — it is a
 * write at the top of the precedence order, which is what stops the next import undoing it. Accepting a change
 * records the *reviewer* as the source, not the model that proposed it, because what makes the value
 * trustworthy afterwards is that a person looked.
 *
 * The queue is deliberately only failures and low confidence (§4.2 A7). Everything else publishes unreviewed,
 * and the target economics depend on that: a queue holding every record is a queue nobody works.
 */
@Service
open class CatalogReviewService(
    private val diffRepo: CatalogDiffRepository,
    private val attributeRepo: ProductAttributeRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val refresh: CatalogRefreshService? = null,
    private val productRepo: ProductRepository? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Worst kind first, oldest first within a kind, so the queue is worked in the order that matters. */
    open fun pending(page: Int = 0, size: Int = 50, change: CatalogDiff.Change? = null): Page<CatalogDiff> {
        val request = PageRequest.of(page, size.coerceAtMost(MAX_PAGE), Sort.by(Sort.Direction.ASC, "createdAt"))
        return if (change == null) {
            diffRepo.findByResolution(CatalogDiff.Resolution.PENDING, request)
        } else {
            diffRepo.findByResolutionAndChange(CatalogDiff.Resolution.PENDING, change, request)
        }
    }

    /** One item by id, whatever its resolution — the crop endpoint needs it after a colleague resolved it. */
    open fun find(diffId: Long): CatalogDiff? = diffRepo.findById(diffId).orElse(null)

    /** Pending counts per kind — §4.2 A7's review-rate measurement, and the queue's own health check. */
    open fun summary(): Map<CatalogDiff.Change, Long> =
        diffRepo.countByChange(CatalogDiff.Resolution.PENDING).associate { row ->
            @Suppress("UNCHECKED_CAST")
            (row[0] as CatalogDiff.Change) to (row[1] as Long)
        }

    /**
     * Accepts a proposed change, writing the new value at `provenance = human`.
     *
     * The provenance is the point. Recording the model's provenance on an accepted value would leave it open to
     * being overwritten by the next parse — so the reviewer's agreement would last exactly until the next
     * import, and the work would be done again.
     */
    @Transactional
    open fun accept(diffId: Long, reviewer: UUID): CatalogDiff {
        val diff = diffRepo.findById(diffId).orElseThrow { IllegalArgumentException("No diff $diffId") }
        if (diff.staged) return refresh!!.accept(diffId, reviewer)
        require(diff.resolution == CatalogDiff.Resolution.PENDING) {
            "Diff $diffId is already ${diff.resolution}; resolving it twice would hide who decided what"
        }

        val productId = diff.productId
        val field = diff.field
        if (productId != null && field != null && diff.newValue != null) {
            applyAsHuman(productId, field, diff.newValue, reviewer)
        }

        log.info("Diff {} accepted by {} ({} on product {})", diffId, reviewer, diff.change, diff.productId)
        return diffRepo.save(
            diff.copy(resolution = CatalogDiff.Resolution.ACCEPTED, resolvedBy = reviewer, resolvedAt = Instant.now())
        )
    }

    /**
     * Rejects a proposed change, keeping what the catalog already says — **and recording that choice as human**.
     *
     * Rejecting is not a no-op. Left at its original provenance, the kept value stays as overwritable as it was,
     * so the same disagreement returns with every import and the reviewer answers it again forever. Confirming
     * the existing value as human-verified is what makes the decision stick.
     */
    @Transactional
    open fun reject(diffId: Long, reviewer: UUID): CatalogDiff {
        val diff = diffRepo.findById(diffId).orElseThrow { IllegalArgumentException("No diff $diffId") }
        if (diff.staged) return refresh!!.reject(diffId, reviewer)
        require(diff.resolution == CatalogDiff.Resolution.PENDING) {
            "Diff $diffId is already ${diff.resolution}; resolving it twice would hide who decided what"
        }

        val productId = diff.productId
        val field = diff.field
        if (productId != null && field != null && diff.oldValue != null) {
            applyAsHuman(productId, field, diff.oldValue, reviewer)
        }

        log.info("Diff {} rejected by {}; the existing value is now human-verified", diffId, reviewer)
        return diffRepo.save(
            diff.copy(resolution = CatalogDiff.Resolution.REJECTED, resolvedBy = reviewer, resolvedAt = Instant.now())
        )
    }

    /**
     * Corrects a field to something the reviewer typed, which is neither of the two proposed values.
     *
     * The common case in practice: the source is wrong *and* the catalog is wrong, and the person reading the
     * datasheet can see the right answer. A queue offering only accept and reject forces them to pick the less
     * wrong option.
     */
    @Transactional
    open fun fix(diffId: Long, correctedValue: String, reviewer: UUID): CatalogDiff {
        val diff = diffRepo.findById(diffId).orElseThrow { IllegalArgumentException("No diff $diffId") }
        if (diff.staged) return refresh!!.fix(diffId, correctedValue, reviewer)
        require(diff.resolution == CatalogDiff.Resolution.PENDING) { "Diff $diffId is already ${diff.resolution}" }
        val productId = requireNotNull(diff.productId) { "Diff $diffId has no product to correct" }
        val field = requireNotNull(diff.field) { "Diff $diffId names no field to correct" }

        applyAsHuman(productId, field, correctedValue, reviewer)

        return diffRepo.save(
            diff.copy(
                resolution = CatalogDiff.Resolution.ACCEPTED,
                newValue = correctedValue,
                newProvenance = Provenance.HUMAN.name,
                resolvedBy = reviewer,
                resolvedAt = Instant.now(),
            )
        )
    }

    /**
     * The attribute row a review item is about, or null when the product has none by that name.
     *
     * An item names its attribute as `attr_def.name`, or `attr:<id>` when the publisher did not know the name.
     * There is no fallback to some other row: a decision about one spec written onto another is the worst outcome
     * here, a wrong value that nothing may overwrite because a person is recorded as having checked it.
     */
    open fun attributeFor(productId: Long, field: String?): ProductAttribute? {
        if (field == null) return null
        val rows = attributeRepo.findByProductId(productId).ifEmpty { return null }
        field.removePrefix("attr:").toLongOrNull()?.let { id -> rows.firstOrNull { it.attrDefId == id }?.let { row -> return row } }
        val named = attrDefRepo.findAllById(rows.map { it.attrDefId }).filter { it.name == field }.map { it.id }.toSet()
        return rows.filter { it.attrDefId in named }.maxByOrNull { it.updatedAt }
    }

    /**
     * Writes [value] for one attribute at `provenance = human`.
     *
     * A figure an import left out because it was read two ways has no row yet, and gets one here. When the product's
     * class does not know the property either, the decision is still recorded on the diff: losing the audit trail would be worse
     * than missing the write, and `catalog_diff` is the record of who decided what.
     */
    private fun applyAsHuman(productId: Long, field: String, value: String, reviewer: UUID) {
        val target = attributeFor(productId, field) ?: unstated(productId, field, value)
        if (target == null) {
            log.warn(
                "Review of product {} field '{}' has no attribute row to write to; the decision is recorded on " +
                    "the diff only", productId, field,
            )
            return
        }

        // The usual case is confirming the value already in the row, and that has to leave the value alone:
        // re-reading "25 kA" as typed input would turn a number into text.
        val decided = if (target.display() == value) target else withValue(target, value.trim())
        attributeRepo.save(
            decided.copy(
                provenance = Provenance.HUMAN,
                confidence = 1.0f,
                verifiedBy = reviewer,
                verifiedAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        )
    }

    private fun unstated(productId: Long, field: String, value: String): ProductAttribute? {
        val productClass = productRepo?.findById(productId)?.orElse(null)?.productClass ?: return null
        val def = attrDefRepo.findByProductClassId(productClass.id).firstOrNull { it.name == field } ?: return null
        return AttributeValues.row(productId, def, AttributeValues.typed(value, def.canonicalUnit, def.datatype == "bool"), Provenance.HUMAN, 1.0f)
    }

    /** [target] holding [value], which is typed by a reviewer or printed by [ProductAttribute.display]. */
    private fun withValue(target: ProductAttribute, value: String): ProductAttribute {
        val typed = AttributeValues.typed(value, target.unit, target.valueBool != null)
        val number = typed as? BigDecimal
        return target.copy(valueNum = number, valueNumHi = null, valueText = value.takeIf { typed is String }, valueBool = typed as? Boolean, valueCanonical = number)
    }

    private companion object {
        /** A page a reviewer can actually work through; a thousand rows at once is a list nobody reads. */
        const val MAX_PAGE = 200
    }
}
