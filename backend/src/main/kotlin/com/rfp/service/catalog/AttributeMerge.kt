package com.rfp.service.catalog

import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance

/**
 * The field-level precedence merge of §4.2 A8: `human > feed > decoder > cert_registry > llm_parse > scrape`,
 * and *"a lower-precedence write NEVER overwrites a higher-precedence value; it raises a catalog_diff"*.
 *
 * This is the rule that makes review worth doing. Without it, a reviewer corrects a breaking capacity on Monday
 * and the next catalog import quietly puts the model's wrong value back on Tuesday — and the data cannot even
 * show that it happened. With it, the incoming value is refused and the disagreement becomes a visible row.
 */
object AttributeMerge {

    /** What the merge decided, so the caller can act on a refusal instead of discovering nothing changed. */
    sealed interface Outcome {
        /** No value existed; the incoming one is written. */
        data class Inserted(val value: ProductAttribute) : Outcome

        /** The incoming value outranks what was there, or matches its rank and differs. */
        data class Updated(val value: ProductAttribute, val replaced: ProductAttribute) : Outcome

        /**
         * The existing value wins. [conflict] is true when the two actually disagree, which is what §4.2 A8
         * calls a `catalog_diff` — a refusal that changes nothing is noise, a refusal that hides a contradiction
         * is a bug waiting to surface in a client's compliance sheet.
         */
        data class Kept(val existing: ProductAttribute, val rejected: ProductAttribute, val conflict: Boolean) : Outcome

        /** The two agree, so there is nothing to do and nothing to report. */
        data class Unchanged(val existing: ProductAttribute) : Outcome
    }

    /**
     * Decides what should happen when [incoming] arrives for an attribute currently holding [existing].
     *
     * The equal-rank case is the one worth stating: a second `llm_parse` of a *newer* catalog edition should
     * win, because the newer edition is the better source — so equal rank updates. It is only a *lower* rank
     * that is refused.
     */
    fun merge(existing: ProductAttribute?, incoming: ProductAttribute): Outcome {
        if (existing == null) return Outcome.Inserted(incoming)

        val same = sameValue(existing, incoming)

        return when {
            // A human-verified value is never overwritten by a machine, however confident the machine is.
            existing.provenance.outranks(incoming.provenance) ->
                Outcome.Kept(existing, incoming, conflict = !same)

            same && existing.provenance == incoming.provenance -> Outcome.Unchanged(existing)

            // Equal or higher rank: the incoming value is at least as trustworthy and is usually fresher.
            else -> Outcome.Updated(
                value = incoming.copy(
                    id = existing.id,
                    createdAt = existing.createdAt,
                    updatedAt = java.time.Instant.now(),
                ),
                replaced = existing,
            )
        }
    }

    /**
     * Whether two values say the same thing.
     *
     * Numbers are compared by value and not by scale, because `63` and `63.00` are the same breaking capacity
     * and treating them as a change would fill the diff queue with nothing. Text is compared case-insensitively
     * and trimmed, for the same reason — `AttributeSchemaService` already owns real synonym merging, and a merge
     * that re-litigated spelling here would duplicate it badly.
     */
    internal fun sameValue(a: ProductAttribute, b: ProductAttribute): Boolean {
        if ((a.valueNum == null) != (b.valueNum == null)) return false
        if (a.valueNum != null && b.valueNum != null && a.valueNum.compareTo(b.valueNum) != 0) return false
        if ((a.valueNumHi == null) != (b.valueNumHi == null)) return false
        if (a.valueNumHi != null && b.valueNumHi != null && a.valueNumHi.compareTo(b.valueNumHi) != 0) return false
        if (!a.valueText.equalsNormalized(b.valueText)) return false
        if (a.valueBool != b.valueBool) return false
        // A value in different units is a different claim until normalisation says otherwise, and normalisation
        // has already run by the time a value reaches the merge.
        if (!a.unit.equalsNormalized(b.unit)) return false
        return true
    }

    private fun String?.equalsNormalized(other: String?): Boolean =
        this?.trim()?.lowercase() == other?.trim()?.lowercase()

    /**
     * §4.1: `sellable` is set ONLY from a T0 distributor file — never from a datasheet, a web page, or a
     * model's reading of either. Returns the value that should be stored, which is the existing one whenever the
     * incoming source has no business asserting it.
     */
    fun mergeSellable(existing: Boolean?, incoming: Boolean?, from: Provenance): Boolean? =
        if (from.maySetSellable) incoming ?: existing else existing
}
