package com.rfp.service.catalog

import com.rfp.domain.CatalogDiff
import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import com.rfp.repository.CatalogDiffRepository
import com.rfp.repository.ProductAttributeRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.Optional
import java.util.UUID

/**
 * Stage A7 (§4.2). The clause that carries the mechanism is *"every fix writes `provenance='human'`"*: a
 * reviewer's decision is not an annotation on the side, it is a write at the top of the precedence order, which
 * is what stops the next import undoing it.
 */
class CatalogReviewServiceTest {

    private val reviewer: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    private val diffRepo = mockk<CatalogDiffRepository>()
    private val attributeRepo = mockk<ProductAttributeRepository>()
    private val attrDefRepo = mockk<com.rfp.repository.AttributeDefRepository>()
    private val service = CatalogReviewService(diffRepo, attributeRepo, attrDefRepo)

    private val existingAttribute = ProductAttribute(
        id = 55, productId = 7, attrDefId = 1,
        valueNum = BigDecimal("25"), valueCanonical = BigDecimal("25"),
        provenance = Provenance.LLM_PARSE, confidence = 0.8f, sourceAnchor = """{"page":3}""",
    )

    private fun def(id: Long, name: String) = com.rfp.domain.AttributeDef(id = id,
        productClass = com.rfp.domain.ProductClass(id = 1, name = "Breaker"), name = name, label = name, datatype = "numeric", matchOp = "eq")

    private fun diff(
        change: CatalogDiff.Change = CatalogDiff.Change.FIELD_CHANGED,
        resolution: CatalogDiff.Resolution = CatalogDiff.Resolution.PENDING,
        old: String? = "25",
        new: String? = "36",
    ) = CatalogDiff(
        id = 9, productId = 7, change = change, field = "1",
        oldValue = old, newValue = new,
        oldProvenance = "LLM_PARSE", newProvenance = "FEED",
        resolution = resolution,
        resolvedBy = if (resolution == CatalogDiff.Resolution.PENDING) null else reviewer,
        resolvedAt = if (resolution == CatalogDiff.Resolution.PENDING) null else java.time.Instant.now(),
    )

    private fun stubRepos(
        d: CatalogDiff = diff(),
    ): Pair<io.mockk.CapturingSlot<ProductAttribute>, io.mockk.CapturingSlot<CatalogDiff>> {
        val attributeSlot = slot<ProductAttribute>()
        val diffSlot = slot<CatalogDiff>()
        every { diffRepo.findById(9) } returns Optional.of(d)
        every { diffRepo.save(capture(diffSlot)) } answers { diffSlot.captured }
        every { attributeRepo.findByProductId(7) } returns listOf(existingAttribute)
        every { attrDefRepo.findAllById(any()) } returns listOf(def(1, "breaking_capacity_ka"), def(2, "poles"))
        every { attributeRepo.save(capture(attributeSlot)) } answers { attributeSlot.captured }
        return attributeSlot to diffSlot
    }


    @Test
    fun `accepting writes the new value as human, not as the source that proposed it`() {
        val (attributeSlot, diffSlot) = stubRepos()

        service.accept(9, reviewer)

        // Recording FEED here would leave the value as overwritable as before, so the reviewer's agreement
        // would last exactly until the next import.
        assertThat(attributeSlot.captured.provenance).isEqualTo(Provenance.HUMAN)
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("36")
        assertThat(attributeSlot.captured.confidence).isEqualTo(1.0f)
        assertThat(attributeSlot.captured.verifiedBy).isEqualTo(reviewer)
        assertThat(attributeSlot.captured.verifiedAt).isNotNull()
        assertThat(diffSlot.captured.resolution).isEqualTo(CatalogDiff.Resolution.ACCEPTED)
    }

    @Test
    fun `rejecting confirms the existing value as human, because it is not a no-op`() {
        val (attributeSlot, diffSlot) = stubRepos()

        service.reject(9, reviewer)

        // Left at LLM_PARSE the kept value stays overwritable, so the same disagreement returns with every
        // import and the reviewer answers it again forever.
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("25")
        assertThat(attributeSlot.captured.provenance).isEqualTo(Provenance.HUMAN)
        assertThat(diffSlot.captured.resolution).isEqualTo(CatalogDiff.Resolution.REJECTED)
    }

    @Test
    fun `a reviewer can type a value that is neither of the two proposed`() {
        val (attributeSlot, diffSlot) = stubRepos()

        service.fix(9, "50", reviewer)

        // The common case: the source is wrong and the catalog is wrong, and the person reading the datasheet
        // can see the right answer. Accept-or-reject alone forces them to pick the less wrong option.
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("50")
        assertThat(attributeSlot.captured.provenance).isEqualTo(Provenance.HUMAN)
        assertThat(diffSlot.captured.newValue).isEqualTo("50")
        assertThat(diffSlot.captured.newProvenance).isEqualTo("HUMAN")
    }

    @Test
    fun `a textual correction is stored as text, not forced into a number`() {
        val (attributeSlot, _) = stubRepos()

        service.fix(9, "IP54", reviewer)

        assertThat(attributeSlot.captured.valueText).isEqualTo("IP54")
        assertThat(attributeSlot.captured.valueNum).isNull()
    }

    @Test
    fun `an already-resolved diff cannot be resolved again`() {
        every { diffRepo.findById(9) } returns Optional.of(diff(resolution = CatalogDiff.Resolution.ACCEPTED))

        // Resolving twice would overwrite who decided what, which is the one thing catalog_diff exists to record.
        assertThatThrownBy { service.accept(9, reviewer) }.hasMessageContaining("already ACCEPTED")
        assertThatThrownBy { service.reject(9, reviewer) }.hasMessageContaining("already ACCEPTED")
    }

    @Test
    fun `an unknown diff fails loudly`() {
        every { diffRepo.findById(404) } returns Optional.empty()

        assertThatThrownBy { service.accept(404, reviewer) }.hasMessageContaining("No diff 404")
    }

    @Test
    fun `a decision on a product with no attribute row is still recorded on the diff`() {
        val diffSlot = slot<CatalogDiff>()
        every { diffRepo.findById(9) } returns Optional.of(diff())
        every { diffRepo.save(capture(diffSlot)) } answers { diffSlot.captured }
        every { attributeRepo.findByProductId(7) } returns emptyList()

        service.accept(9, reviewer)

        // Losing the audit trail would be worse than missing the write: catalog_diff is the record of who
        // decided what.
        assertThat(diffSlot.captured.resolution).isEqualTo(CatalogDiff.Resolution.ACCEPTED)
        assertThat(diffSlot.captured.resolvedBy).isEqualTo(reviewer)
    }

    @Test
    fun `a disappeared diff resolves without needing a field to write`() {
        val diffSlot = slot<CatalogDiff>()
        every { diffRepo.findById(9) } returns Optional.of(
            CatalogDiff(id = 9, productId = 7, change = CatalogDiff.Change.DISAPPEARED, newValue = "obsolete")
        )
        every { diffRepo.save(capture(diffSlot)) } answers { diffSlot.captured }

        service.accept(9, reviewer)

        assertThat(diffSlot.captured.resolution).isEqualTo(CatalogDiff.Resolution.ACCEPTED)
    }

    @Test
    fun `the summary reports pending counts per kind`() {
        every { diffRepo.countByChange(CatalogDiff.Resolution.PENDING) } returns listOf(
            arrayOf<Any>(CatalogDiff.Change.CONFLICT_WITH_VERIFIED, 3L),
            arrayOf<Any>(CatalogDiff.Change.FIELD_CHANGED, 412L),
        )

        val summary = service.summary()

        // §4.2 A7 measures review rate per principal: a queue growing faster than it clears means the parser or
        // the lexicon needs work, not that more reviewers are needed.
        assertThat(summary[CatalogDiff.Change.CONFLICT_WITH_VERIFIED]).isEqualTo(3L)
        assertThat(summary[CatalogDiff.Change.FIELD_CHANGED]).isEqualTo(412L)
    }

    @Test
    fun `a page size beyond the cap is clamped, because nobody reads a thousand rows`() {
        val captured = slot<org.springframework.data.domain.Pageable>()
        every { diffRepo.findByResolution(any(), capture(captured)) } returns
            org.springframework.data.domain.PageImpl(emptyList())

        service.pending(page = 0, size = 5000)

        assertThat(captured.captured.pageSize).isLessThanOrEqualTo(200)
    }

    @Test
    fun `an item that names its attribute changes that attribute, not the product's first one`() {
        val poles = existingAttribute.copy(id = 56, attrDefId = 2, valueNum = BigDecimal("3"), valueCanonical = BigDecimal("3"))
        val (attributeSlot, _) = stubRepos(diff(old = "3", new = "4").copy(field = "poles"))
        every { attributeRepo.findByProductId(7) } returns listOf(existingAttribute, poles)

        service.accept(9, reviewer)

        assertThat(attributeSlot.captured.id).isEqualTo(56)
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("4")
    }

    @Test
    fun `an item whose attribute is gone writes to no other attribute`() {
        val (_, diffSlot) = stubRepos(diff().copy(field = "ip_rating"))

        service.accept(9, reviewer)

        io.mockk.verify(exactly = 0) { attributeRepo.save(any()) }
        assertThat(diffSlot.captured.resolution).isEqualTo(CatalogDiff.Resolution.ACCEPTED)
    }

    @Test
    fun `confirming a value printed with its unit keeps it a number`() {
        val withUnit = existingAttribute.copy(unit = "kA")
        val (attributeSlot, _) = stubRepos(diff(old = withUnit.display(), new = "36 kA"))
        every { attributeRepo.findByProductId(7) } returns listOf(withUnit)

        service.reject(9, reviewer)
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("25")
        assertThat(attributeSlot.captured.valueText).isNull()

        service.accept(9, reviewer)
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("36")
        assertThat(attributeSlot.captured.unit).isEqualTo("kA")
    }

    @Test
    fun `a range or a yes keeps its type when it is confirmed`() {
        val range = existingAttribute.copy(valueNum = BigDecimal("63"), valueNumHi = BigDecimal("100"), unit = "A")
        val (attributeSlot, _) = stubRepos(diff(old = range.display()))
        every { attributeRepo.findByProductId(7) } returns listOf(range)
        service.reject(9, reviewer)
        assertThat(attributeSlot.captured.valueNumHi).isEqualByComparingTo("100")

        val flag = existingAttribute.copy(valueNum = null, valueCanonical = null, valueBool = false)
        every { attributeRepo.findByProductId(7) } returns listOf(flag)
        every { diffRepo.findById(9) } returns Optional.of(diff(old = "no", new = "yes"))
        service.accept(9, reviewer)
        assertThat(attributeSlot.captured.valueBool).isTrue()
    }

    @Test
    fun `an Arabic-Indic number is stored as a number`() {
        val (attributeSlot, _) = stubRepos()
        service.fix(9, "\u0665\u0660", reviewer)
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("50")
    }

    @Test
    fun `deciding between two readings of a figure the import left out writes it`() {
        val (attributeSlot, _) = stubRepos(diff(old = "160", new = "320").copy(field = "rated_current_a"))
        val breaker = def(3, "rated_current_a")
        every { attrDefRepo.findByProductClassId(1) } returns listOf(breaker)
        val products = mockk<com.rfp.repository.ProductRepository> {
            every { findById(7) } returns Optional.of(com.rfp.domain.Product(id = 7, supplier = com.rfp.domain.Supplier(id = 1, name = "ABB"), productClass = breaker.productClass, name = "Breaker", source = "upload"))
        }

        CatalogReviewService(diffRepo, attributeRepo, attrDefRepo, productRepo = products).accept(9, reviewer)

        assertThat(attributeSlot.captured.attrDefId).isEqualTo(3)
        assertThat(attributeSlot.captured.valueNum).isEqualByComparingTo("320")
        assertThat(attributeSlot.captured.provenance).isEqualTo(Provenance.HUMAN)
    }
}
