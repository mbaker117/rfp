package com.rfp.service.catalog

import com.rfp.domain.CatalogDiff
import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import org.slf4j.LoggerFactory

/**
 * Stage A8 of §4.2: *"Publish. Field-level precedence merge (human > feed > decoder > cert_registry > llm_parse
 * > scrape). Version increment. Incremental refresh of embedding + lexical indexes. Emit ingest_run stats."*
 *
 * This is where [AttributeMerge]'s decision actually takes effect, and where a refusal becomes a visible row
 * rather than a silent no-op. Everything the earlier stages produced is a *candidate*; publishing is the step
 * that decides what the catalog says.
 *
 * Deliberately a pure function over its inputs: given the existing attributes and the candidates, it returns
 * the writes, the diffs and the counts. Persistence belongs to the caller, which keeps the rule that decides
 * what a product *is* testable without a database — and that rule is the one worth being certain about.
 */
class CatalogPublisher {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * What publishing one product would do.
     *
     * [toWrite] is already merged and ready to persist. [diffs] is what a human should see. [refused] counts
     * writes that a higher-precedence value turned away — a number that climbs run after run means a source and
     * the catalog disagree systematically, which is worth noticing before a client does.
     */
    data class Outcome(
        val toWrite: List<ProductAttribute>,
        val diffs: List<CatalogDiff>,
        val written: Int,
        val refused: Int,
        val unchanged: Int,
        /** True when the product's data changed, so its version and indexes need bumping. */
        val changed: Boolean,
    )

    /**
     * Merges [candidates] into [existing] for one product.
     *
     * [verifiedAttributes] names the attributes a human has checked, by attr-def id. A conflict with one of
     * those is a different kind of event from an ordinary refusal: §4.2 A8 makes it mandatory human resolution,
     * because a source contradicting a person is either a bad source or a changed product and only a person can
     * say which.
     */
    fun publish(
        productId: Long,
        existing: List<ProductAttribute>,
        candidates: List<ProductAttribute>,
        ingestId: Long? = null,
        attributeNames: Map<Long, String> = emptyMap(),
        isNewProduct: Boolean = false,
    ): Outcome {
        val byDef = existing.associateBy { it.attrDefId }
        val toWrite = mutableListOf<ProductAttribute>()
        val diffs = mutableListOf<CatalogDiff>()
        var written = 0
        var refused = 0
        var unchanged = 0

        if (isNewProduct) {
            diffs += CatalogDiff(ingestId = ingestId, productId = productId, change = CatalogDiff.Change.NEW)
        }

        for (candidate in candidates) {
            val current = byDef[candidate.attrDefId]
            val field = attributeNames[candidate.attrDefId] ?: "attr:${candidate.attrDefId}"

            when (val outcome = AttributeMerge.merge(current, candidate)) {
                is AttributeMerge.Outcome.Inserted -> {
                    toWrite += outcome.value
                    written++
                    // Not recorded as a diff on a new product: every attribute of a new product is "new", and a
                    // diff per attribute would bury the changes that matter under thousands that do not.
                    if (!isNewProduct) {
                        diffs += diff(ingestId, productId, field, null, outcome.value, CatalogDiff.Change.FIELD_CHANGED)
                    }
                }

                is AttributeMerge.Outcome.Updated -> {
                    toWrite += outcome.value
                    written++
                    diffs += diff(
                        ingestId, productId, field, outcome.replaced, outcome.value,
                        CatalogDiff.Change.FIELD_CHANGED,
                    )
                }

                is AttributeMerge.Outcome.Kept -> {
                    refused++
                    if (outcome.conflict) {
                        // Only a real disagreement is a task. A lower-precedence source agreeing with the
                        // catalog is good news, and filing it as a review item would train reviewers to ignore
                        // the queue.
                        val verified = outcome.existing.provenance == Provenance.HUMAN
                        diffs += diff(
                            ingestId, productId, field, outcome.existing, outcome.rejected,
                            if (verified) CatalogDiff.Change.CONFLICT_WITH_VERIFIED else CatalogDiff.Change.FIELD_CHANGED,
                        )
                    }
                }

                is AttributeMerge.Outcome.Unchanged -> {
                    unchanged++
                    // The same value read again, this time with the cell it came from. The value did not change, so
                    // there is no diff and no version bump, but a reviewer can now see where it is printed.
                    if (hasBox(candidate) && !hasBox(outcome.existing) || candidate.sourceAnchor != null && outcome.existing.sourceAnchor == null) {
                        toWrite += outcome.existing.copy(
                            sourceDocumentId = candidate.sourceDocumentId,
                            sourceAnchor = candidate.sourceAnchor,
                            sourceSpan = candidate.sourceSpan,
                            confidence = maxOf(candidate.confidence, outcome.existing.confidence),
                            updatedAt = java.time.Instant.now(),
                        )
                    }
                }
            }
        }

        if (refused > 0) {
            log.debug("Product {}: {} attribute write(s) refused by a higher-precedence value", productId, refused)
        }

        return Outcome(toWrite, diffs, written, refused, unchanged, changed = written > 0)
    }

    /**
     * Products the catalog holds that this edition did not mention (§4.3).
     *
     * Proposes `obsolete` and never deletes: a historical tender references the product, and deleting it would
     * break the quote that quoted it. A *partial* run must not call this at all — the products it did not see
     * may simply be the ones it did not read — which is why [seenProductIds] is the caller's responsibility and
     * the existing ingest code already refuses to stale products on a capped or failed run.
     */
    fun disappeared(
        catalogProductIds: Collection<Long>,
        seenProductIds: Collection<Long>,
        ingestId: Long? = null,
    ): List<CatalogDiff> {
        val seen = seenProductIds.toSet()
        return catalogProductIds.filterNot { it in seen }.map { productId ->
            CatalogDiff(
                ingestId = ingestId,
                productId = productId,
                change = CatalogDiff.Change.DISAPPEARED,
                newValue = "obsolete",
                oldValue = "active",
            )
        }
    }

    private fun hasBox(value: ProductAttribute) = value.sourceAnchor?.contains("\"bbox\"") == true

    private fun diff(
        ingestId: Long?,
        productId: Long,
        field: String,
        old: ProductAttribute?,
        new: ProductAttribute,
        change: CatalogDiff.Change,
    ) = CatalogDiff(
        ingestId = ingestId,
        productId = productId,
        change = change,
        field = field,
        oldValue = old?.display(),
        newValue = new.display(),
        oldProvenance = old?.provenance?.name,
        newProvenance = new.provenance.name,
    )
}
