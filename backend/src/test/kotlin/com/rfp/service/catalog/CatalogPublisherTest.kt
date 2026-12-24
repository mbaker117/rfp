package com.rfp.service.catalog

import com.rfp.domain.CatalogDiff
import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Stage A8 (§4.2). Publishing is where the precedence merge takes effect and where a refusal becomes a visible
 * row instead of a silent no-op nobody learns from.
 *
 * Most of these tests are about the review queue's signal-to-noise. A queue that fills with non-events trains
 * reviewers to ignore it, which costs more than having no queue.
 */
class CatalogPublisherTest {

    private val publisher = CatalogPublisher()
    private val names = mapOf(1L to "breaking_capacity_ka", 2L to "poles", 3L to "ip_rating")

    private fun attr(
        defId: Long,
        num: String? = null,
        text: String? = null,
        provenance: Provenance = Provenance.LLM_PARSE,
        id: Long = 0,
    ) = ProductAttribute(
        id = id,
        productId = 7,
        attrDefId = defId,
        valueNum = num?.let(::BigDecimal),
        valueText = text,
        provenance = provenance,
        confidence = if (provenance in setOf(Provenance.HUMAN, Provenance.FEED, Provenance.DECODER)) 1.0f else 0.8f,
        sourceAnchor = """{"page":3}""",
    )

    @Test
    fun `a new attribute is written`() {
        val outcome = publisher.publish(7, emptyList(), listOf(attr(1, num = "25")), attributeNames = names)

        assertThat(outcome.written).isEqualTo(1)
        assertThat(outcome.toWrite.single().valueNum).isEqualByComparingTo("25")
        assertThat(outcome.changed).isTrue()
    }

    @Test
    fun `a higher-precedence source overwrites and the change is recorded`() {
        val existing = listOf(attr(1, num = "36", provenance = Provenance.LLM_PARSE, id = 11))

        val outcome = publisher.publish(
            7, existing, listOf(attr(1, num = "25", provenance = Provenance.FEED)), attributeNames = names,
        )

        assertThat(outcome.written).isEqualTo(1)
        assertThat(outcome.toWrite.single().provenance).isEqualTo(Provenance.FEED)
        val diff = outcome.diffs.single()
        assertThat(diff.change).isEqualTo(CatalogDiff.Change.FIELD_CHANGED)
        assertThat(diff.field).isEqualTo("breaking_capacity_ka")
        assertThat(diff.oldValue).isEqualTo("36")
        assertThat(diff.newValue).isEqualTo("25")
        assertThat(diff.oldProvenance).isEqualTo("LLM_PARSE")
        assertThat(diff.newProvenance).isEqualTo("FEED")
    }

    @Test
    fun `a source contradicting a human gets a mandatory-resolution diff`() {
        val verified = listOf(attr(1, num = "25", provenance = Provenance.HUMAN, id = 11))

        val outcome = publisher.publish(
            7, verified, listOf(attr(1, num = "36", provenance = Provenance.LLM_PARSE)), attributeNames = names,
        )

        assertThat(outcome.written).isZero()
        assertThat(outcome.refused).isEqualTo(1)
        // §4.2 A8 makes this mandatory human resolution: a source contradicting a person is either a bad source
        // or a changed product, and only a person can say which.
        assertThat(outcome.diffs.single().change).isEqualTo(CatalogDiff.Change.CONFLICT_WITH_VERIFIED)
    }

    @Test
    fun `a lower-precedence source that agrees produces no diff at all`() {
        val verified = listOf(attr(1, num = "25", provenance = Provenance.HUMAN, id = 11))

        val outcome = publisher.publish(
            7, verified, listOf(attr(1, num = "25.00", provenance = Provenance.SCRAPE)), attributeNames = names,
        )

        assertThat(outcome.refused).isEqualTo(1)
        // Agreement is good news. Filing it as a review item would train reviewers to ignore the queue.
        assertThat(outcome.diffs).isEmpty()
        assertThat(outcome.changed).isFalse()
    }

    @Test
    fun `an identical re-import writes nothing and reports nothing`() {
        val existing = listOf(attr(1, num = "25", provenance = Provenance.FEED, id = 11))

        val outcome = publisher.publish(
            7, existing, listOf(attr(1, num = "25", provenance = Provenance.FEED)), attributeNames = names,
        )

        assertThat(outcome.unchanged).isEqualTo(1)
        assertThat(outcome.written).isZero()
        assertThat(outcome.diffs).isEmpty()
        assertThat(outcome.changed).describedAs("no version bump for a no-op import").isFalse()
    }

    @Test
    fun `a new product gets one diff, not one per attribute`() {
        val candidates = listOf(attr(1, num = "25"), attr(2, num = "3"), attr(3, text = "IP54"))

        val outcome = publisher.publish(7, emptyList(), candidates, attributeNames = names, isNewProduct = true)

        assertThat(outcome.written).isEqualTo(3)
        // Every attribute of a new product is "new". A diff each would bury the changes that matter under
        // thousands that do not.
        assertThat(outcome.diffs).hasSize(1)
        assertThat(outcome.diffs.single().change).isEqualTo(CatalogDiff.Change.NEW)
    }

    @Test
    fun `several attributes are merged independently in one publish`() {
        val existing = listOf(
            attr(1, num = "25", provenance = Provenance.HUMAN, id = 11),
            attr(2, num = "3", provenance = Provenance.LLM_PARSE, id = 12),
        )
        val candidates = listOf(
            attr(1, num = "36", provenance = Provenance.LLM_PARSE),   // refused, conflicts with a human
            attr(2, num = "4", provenance = Provenance.FEED),          // accepted, feed outranks a parse
            attr(3, text = "IP54", provenance = Provenance.FEED),      // new
        )

        val outcome = publisher.publish(7, existing, candidates, attributeNames = names)

        assertThat(outcome.written).isEqualTo(2)
        assertThat(outcome.refused).isEqualTo(1)
        assertThat(outcome.diffs.map { it.change }).containsExactlyInAnyOrder(
            CatalogDiff.Change.CONFLICT_WITH_VERIFIED,
            CatalogDiff.Change.FIELD_CHANGED,
            CatalogDiff.Change.FIELD_CHANGED,
        )
    }

    // ------------------------------------------------------------ disappeared

    @Test
    fun `a product the new edition does not list is proposed obsolete, never deleted`() {
        val diffs = publisher.disappeared(catalogProductIds = listOf(1, 2, 3), seenProductIds = listOf(1, 3))

        assertThat(diffs).hasSize(1)
        assertThat(diffs.single().productId).isEqualTo(2L)
        assertThat(diffs.single().change).isEqualTo(CatalogDiff.Change.DISAPPEARED)
        // §4.3: a historical tender references it. Deleting it would break the quote that quoted it.
        assertThat(diffs.single().newValue).isEqualTo("obsolete")
    }

    @Test
    fun `a run that saw everything proposes nothing obsolete`() {
        assertThat(publisher.disappeared(listOf(1, 2), listOf(1, 2))).isEmpty()
    }

    @Test
    fun `a diff starts unresolved, and the entity will not let it claim otherwise`() {
        val diff = publisher.disappeared(listOf(1, 2), listOf(1)).single()

        assertThat(diff.resolution).isEqualTo(CatalogDiff.Resolution.PENDING)
        assertThat(diff.resolvedAt).isNull()
        assertThat(diff.resolvedBy).isNull()
    }

    @Test
    fun `an attribute with no known name still produces a usable diff`() {
        // A schema gap must not make the diff unreadable; the def id is at least traceable.
        val existing = listOf(attr(9, num = "1", provenance = Provenance.FEED, id = 11))

        val outcome = publisher.publish(7, existing, listOf(attr(9, num = "2", provenance = Provenance.FEED)))

        assertThat(outcome.diffs.single().field).isEqualTo("attr:9")
    }

    @Test
    fun `reading the same value again with its cell adds the cell, and asks nobody to review it`() {
        val existing = listOf(attr(1, num = "25", id = 11))
        val withCell = attr(1, num = "25").copy(sourceAnchor = """{"page":3,"bbox":[1.0,2.0,3.0,4.0]}""", sourceSpan = "25 kA", sourceDocumentId = 5)

        val outcome = publisher.publish(7, existing, listOf(withCell), attributeNames = names)

        assertThat(outcome.toWrite.single().id).isEqualTo(11)
        assertThat(outcome.toWrite.single().sourceAnchor).contains("bbox")
        assertThat(outcome.toWrite.single().sourceDocumentId).isEqualTo(5)
        assertThat(outcome.diffs).isEmpty()
        assertThat(outcome.changed).isFalse()
    }

    @Test
    fun `a page-only anchor does not replace a cell`() {
        val existing = listOf(attr(1, num = "25", id = 11).copy(sourceAnchor = """{"page":3,"bbox":[1.0,2.0,3.0,4.0]}"""))

        assertThat(publisher.publish(7, existing, listOf(attr(1, num = "25")), attributeNames = names).toWrite).isEmpty()
    }
}
