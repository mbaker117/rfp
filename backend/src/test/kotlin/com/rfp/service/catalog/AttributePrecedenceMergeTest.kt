package com.rfp.service.catalog

import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * §4.2 A8: `human > feed > decoder > cert_registry > llm_parse > scrape`, and a lower-precedence write never
 * overwrites a higher-precedence value.
 *
 * This is the rule that makes review worth doing: without it a reviewer's correction is undone by the next
 * import, and nothing in the data shows that it happened.
 */
class AttributePrecedenceMergeTest {

    private fun attr(
        value: Any,
        provenance: Provenance,
        unit: String? = null,
        hi: BigDecimal? = null,
        confidence: Float = if (provenance in setOf(Provenance.HUMAN, Provenance.FEED, Provenance.DECODER)) 1.0f else 0.8f,
        id: Long = 0,
    ) = ProductAttribute(
        id = id,
        productId = 1,
        attrDefId = 2,
        valueNum = value as? BigDecimal,
        valueNumHi = hi,
        valueText = value as? String,
        valueBool = value as? Boolean,
        unit = unit,
        provenance = provenance,
        confidence = confidence,
        sourceAnchor = """{"page":1}""",
    )

    // --------------------------------------------------------- precedence

    @Test
    fun `a model cannot overwrite what a human verified`() {
        val verified = attr(BigDecimal("25"), Provenance.HUMAN, "kA", id = 7)
        val parsed = attr(BigDecimal("36"), Provenance.LLM_PARSE, "kA")

        val outcome = AttributeMerge.merge(verified, parsed)

        assertThat(outcome).isInstanceOf(AttributeMerge.Outcome.Kept::class.java)
        val kept = outcome as AttributeMerge.Outcome.Kept
        assertThat(kept.existing.valueNum).isEqualByComparingTo("25")
        // The disagreement is reported, not buried: §4.2 A8 raises a catalog_diff for exactly this.
        assertThat(kept.conflict).isTrue()
    }

    @Test
    fun `a refusal that changes nothing is not reported as a conflict`() {
        val verified = attr(BigDecimal("25"), Provenance.HUMAN, "kA", id = 7)
        val parsedSame = attr(BigDecimal("25.00"), Provenance.LLM_PARSE, "kA")

        val outcome = AttributeMerge.merge(verified, parsedSame) as AttributeMerge.Outcome.Kept

        // A model agreeing with the human is good news, not a review task.
        assertThat(outcome.conflict).isFalse()
    }

    @Test
    fun `the full precedence order holds in both directions`() {
        val order = listOf(
            Provenance.SCRAPE, Provenance.LLM_PARSE, Provenance.CERT_REGISTRY,
            Provenance.DECODER, Provenance.FEED, Provenance.HUMAN,
        )

        order.forEachIndexed { i, lower ->
            order.drop(i + 1).forEach { higher ->
                assertThat(higher.outranks(lower)).describedAs("%s outranks %s", higher, lower).isTrue()
                assertThat(lower.outranks(higher)).describedAs("%s does not outrank %s", lower, higher).isFalse()
            }
        }
    }

    @Test
    fun `a scrape loses to everything, including a model parse`() {
        val parsed = attr("IP54", Provenance.LLM_PARSE, id = 3)
        val scraped = attr("IP66", Provenance.SCRAPE)

        val outcome = AttributeMerge.merge(parsed, scraped)

        assertThat(outcome).isInstanceOf(AttributeMerge.Outcome.Kept::class.java)
    }

    @Test
    fun `a feed overwrites a model parse`() {
        val parsed = attr(BigDecimal("36"), Provenance.LLM_PARSE, "kA", id = 9)
        val fromFeed = attr(BigDecimal("25"), Provenance.FEED, "kA")

        val outcome = AttributeMerge.merge(parsed, fromFeed)

        assertThat(outcome).isInstanceOf(AttributeMerge.Outcome.Updated::class.java)
        val updated = outcome as AttributeMerge.Outcome.Updated
        assertThat(updated.value.valueNum).isEqualByComparingTo("25")
        assertThat(updated.value.provenance).isEqualTo(Provenance.FEED)
        // The row is updated in place, so the attribute keeps its identity and its creation time.
        assertThat(updated.value.id).isEqualTo(9)
        assertThat(updated.value.createdAt).isEqualTo(parsed.createdAt)
    }

    @Test
    fun `an equal-rank reparse wins, because a newer edition is the better source`() {
        val oldEdition = attr(BigDecimal("36"), Provenance.LLM_PARSE, "kA", id = 4)
        val newEdition = attr(BigDecimal("50"), Provenance.LLM_PARSE, "kA")

        val outcome = AttributeMerge.merge(oldEdition, newEdition)

        assertThat(outcome).isInstanceOf(AttributeMerge.Outcome.Updated::class.java)
        assertThat((outcome as AttributeMerge.Outcome.Updated).value.valueNum).isEqualByComparingTo("50")
    }

    @Test
    fun `a first value is simply inserted`() {
        val outcome = AttributeMerge.merge(null, attr(BigDecimal("63"), Provenance.DECODER, "A"))

        assertThat(outcome).isInstanceOf(AttributeMerge.Outcome.Inserted::class.java)
    }

    @Test
    fun `an identical value from the same source is a no-op`() {
        val existing = attr(BigDecimal("63"), Provenance.FEED, "A", id = 5)

        val outcome = AttributeMerge.merge(existing, attr(BigDecimal("63"), Provenance.FEED, "A"))

        assertThat(outcome).isInstanceOf(AttributeMerge.Outcome.Unchanged::class.java)
    }

    // ------------------------------------------------------ value equality

    @Test
    fun `scale is not a change, so 63 and 63_00 do not fill the diff queue`() {
        assertThat(AttributeMerge.sameValue(attr(BigDecimal("63"), Provenance.FEED), attr(BigDecimal("63.00"), Provenance.FEED)))
            .isTrue()
    }

    @Test
    fun `a different unit is a different claim`() {
        assertThat(
            AttributeMerge.sameValue(
                attr(BigDecimal("4"), Provenance.FEED, "in"),
                attr(BigDecimal("4"), Provenance.FEED, "mm"),
            )
        ).isFalse()
    }

    @Test
    fun `a range differs from a single value`() {
        val single = attr(BigDecimal("63"), Provenance.FEED, "A")
        val range = attr(BigDecimal("63"), Provenance.FEED, "A", hi = BigDecimal("100"))

        assertThat(AttributeMerge.sameValue(single, range)).isFalse()
    }

    @Test
    fun `text is compared without case or padding, because spelling is handled elsewhere`() {
        assertThat(AttributeMerge.sameValue(attr(" IP54 ", Provenance.FEED), attr("ip54", Provenance.FEED))).isTrue()
    }

    // ----------------------------------------------------------- sellable

    @Test
    fun `only a T0 source may say a product is sellable`() {
        // §4.1: a scrape and a datasheet parse never write sellable. Null stays null rather than becoming false,
        // because "we cannot confirm" is not "we do not sell it" — treating it as false silently drops the
        // product from every match.
        assertThat(AttributeMerge.mergeSellable(null, true, Provenance.SCRAPE)).isNull()
        assertThat(AttributeMerge.mergeSellable(null, true, Provenance.LLM_PARSE)).isNull()
        assertThat(AttributeMerge.mergeSellable(null, true, Provenance.DECODER)).isNull()
        assertThat(AttributeMerge.mergeSellable(null, true, Provenance.FEED)).isTrue()
        assertThat(AttributeMerge.mergeSellable(null, true, Provenance.HUMAN)).isTrue()
    }

    @Test
    fun `a lower-tier source cannot unset sellable either`() {
        assertThat(AttributeMerge.mergeSellable(true, false, Provenance.SCRAPE)).isTrue()
    }

    // ------------------------------------------------------- the invariants

    @Test
    fun `an attribute row must state exactly one value`() {
        assertThatThrownBy {
            ProductAttribute(productId = 1, attrDefId = 2, provenance = Provenance.FEED)
        }.hasMessageContaining("exactly one value")

        assertThatThrownBy {
            ProductAttribute(
                productId = 1, attrDefId = 2, provenance = Provenance.FEED,
                valueNum = BigDecimal.ONE, valueText = "one",
            )
        }.hasMessageContaining("exactly one value")
    }

    @Test
    fun `a trusted provenance cannot carry a guess's confidence`() {
        assertThatThrownBy {
            ProductAttribute(
                productId = 1, attrDefId = 2, provenance = Provenance.HUMAN,
                valueNum = BigDecimal.ONE, confidence = 0.6f,
            )
        }.hasMessageContaining("confidence must be 1.0")
    }

    @Test
    fun `an inverted range is rejected`() {
        assertThatThrownBy {
            ProductAttribute(
                productId = 1, attrDefId = 2, provenance = Provenance.FEED,
                valueNum = BigDecimal("100"), valueNumHi = BigDecimal("63"),
            )
        }.hasMessageContaining("lower bound")
    }

    @Test
    fun `a human value needs no anchor, but a parsed one does`() {
        val human = ProductAttribute(
            productId = 1, attrDefId = 2, provenance = Provenance.HUMAN, valueText = "IP54",
        )
        val parsed = ProductAttribute(
            productId = 1, attrDefId = 2, provenance = Provenance.LLM_PARSE, valueText = "IP54", confidence = 0.9f,
        )

        assertThat(human.anchored).isTrue()
        assertThat(parsed.anchored).isFalse()
    }
}
