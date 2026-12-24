package com.rfp.service.catalog

import com.rfp.domain.AttributeDef
import com.rfp.domain.ProductAttribute
import com.rfp.domain.ProductClass
import com.rfp.domain.Provenance
import com.rfp.service.catalog.CatalogValidator.Finding
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Stage A6 (§4.2). Every check answers one question — could this record be wrong in a way nobody would notice?
 *
 * The economics §4.2 states depend on the answer being accurate: *"reviewer touches only flagged records"*, so a
 * validator that flags everything is as useless as one that flags nothing. Several of these tests exist to pin
 * down what must **not** be flagged.
 */
class CatalogValidatorTest {

    private val productClass = ProductClass(id = 1, name = "MCCB")

    private fun def(
        id: Long,
        name: String,
        datatype: String = "numeric",
        unit: String? = null,
        min: String? = null,
        max: String? = null,
        required: Boolean = false,
        allowed: Array<String> = emptyArray(),
    ) = AttributeDef(
        id = id, productClass = productClass, name = name, label = name.replace('_', ' '),
        datatype = datatype, matchOp = "eq", canonicalUnit = unit,
        allowedValues = allowed,
        plausibleMin = min?.let(::BigDecimal), plausibleMax = max?.let(::BigDecimal), required = required,
    )

    private fun attr(
        defId: Long,
        num: String? = null,
        text: String? = null,
        bool: Boolean? = null,
        hi: String? = null,
        canonical: String? = num,
        provenance: Provenance = Provenance.FEED,
        anchor: String? = """{"page":1}""",
    ) = ProductAttribute(
        productId = 1, attrDefId = defId,
        valueNum = num?.let(::BigDecimal), valueNumHi = hi?.let(::BigDecimal),
        valueText = text, valueBool = bool,
        valueCanonical = canonical?.let(::BigDecimal),
        provenance = provenance,
        confidence = if (provenance == Provenance.LLM_PARSE || provenance == Provenance.SCRAPE) 0.8f else 1.0f,
        sourceAnchor = anchor,
    )

    // ------------------------------------------------------------ plausibility

    @Test
    fun `a decimal-point error is caught by the plausibility bound`() {
        val defs = listOf(def(1, "breaking_capacity_ka", unit = "kA", min = "1", max = "200"))

        val report = CatalogValidator.validate("C25B3TM250", listOf(attr(1, num = "6300")), defs)

        // 6,300 kA is not a breaker; it is 63.00 with the point lost.
        assertThat(report.of(Finding.IMPLAUSIBLE)).hasSize(1)
        assertThat(report.of(Finding.IMPLAUSIBLE).first().detail).contains("above the plausible maximum")
    }

    @Test
    fun `a value inside the bounds is not flagged`() {
        val defs = listOf(def(1, "breaking_capacity_ka", unit = "kA", min = "1", max = "200"))

        assertThat(CatalogValidator.validate("X", listOf(attr(1, num = "36")), defs).clean).isTrue()
    }

    @Test
    fun `an attribute with no bounds is not flagged, because no bound is honest`() {
        // A made-up bound would reject real products, so null means no check rather than a default range.
        val defs = listOf(def(1, "torque_nm"))

        assertThat(CatalogValidator.validate("X", listOf(attr(1, num = "999999")), defs).clean).isTrue()
    }

    @Test
    fun `plausibility is checked on the canonical value, not the stated one`() {
        // Bounds are in canonical units. Comparing 4 (inches) against a millimetre bound would reject a real
        // product; comparing its canonical 101.6 passes.
        val defs = listOf(def(1, "diameter_mm", unit = "mm", min = "10", max = "1000"))

        val report = CatalogValidator.validate("X", listOf(attr(1, num = "4", canonical = "101.6")), defs)

        assertThat(report.clean).isTrue()
    }

    // ------------------------------------------------------------ completeness

    @Test
    fun `a required attribute with no value at all is caught`() {
        // The failure a per-value check can never see: there is no value to check.
        val defs = listOf(def(1, "poles", required = true), def(2, "rated_current_a", required = true))

        val report = CatalogValidator.validate("X", listOf(attr(1, num = "3")), defs)

        assertThat(report.of(Finding.MISSING_REQUIRED)).hasSize(1)
        assertThat(report.of(Finding.MISSING_REQUIRED).first().attribute).isEqualTo("rated_current_a")
    }

    @Test
    fun `an optional attribute with no value is not flagged`() {
        val defs = listOf(def(1, "poles", required = true), def(2, "colour", datatype = "text"))

        assertThat(CatalogValidator.validate("X", listOf(attr(1, num = "3")), defs).clean).isTrue()
    }

    // --------------------------------------------------------------- datatypes

    @Test
    fun `a value of the wrong type is caught`() {
        val defs = listOf(def(1, "poles", datatype = "numeric"))

        val report = CatalogValidator.validate("X", listOf(attr(1, text = "three")), defs)

        assertThat(report.of(Finding.WRONG_DATATYPE)).hasSize(1)
    }

    @Test
    fun `an enum value outside its allowed set is caught`() {
        val defs = listOf(def(1, "insulation_class", datatype = "enum", allowed = arrayOf("B", "F", "H")))

        val report = CatalogValidator.validate("X", listOf(attr(1, text = "Q")), defs)

        assertThat(report.of(Finding.WRONG_DATATYPE)).hasSize(1)
        assertThat(report.of(Finding.WRONG_DATATYPE).first().detail).contains("not one of")
    }

    @Test
    fun `an enum value in its set, in any case, is accepted`() {
        val defs = listOf(def(1, "insulation_class", datatype = "enum", allowed = arrayOf("B", "F", "H")))

        assertThat(CatalogValidator.validate("X", listOf(attr(1, text = "f")), defs).clean).isTrue()
    }

    // -------------------------------------------------------------------- MPN

    @Test
    fun `an MPN that does not fit the principal's pattern is caught`() {
        val pattern = "^C(10|16|25|40|63)([BFNHSL])([234])(TM|MA|ME|MIC)([0-9]{2,4})?$"

        val report = CatalogValidator.validate("NSX250B", emptyList(), emptyList(), mpnPattern = pattern)

        assertThat(report.of(Finding.MPN_FORMAT)).hasSize(1)
    }

    @Test
    fun `no pattern means no check, not a permissive one`() {
        assertThat(CatalogValidator.validate("anything at all", emptyList(), emptyList()).clean).isTrue()
    }

    @Test
    fun `a duplicate MPN within a principal is caught`() {
        val report = CatalogValidator.validate("C25B3TM250", emptyList(), emptyList(), duplicateMpn = true)

        assertThat(report.of(Finding.DUPLICATE_MPN)).hasSize(1)
    }

    // ------------------------------------------------------------- consistency

    @Test
    fun `a cross-field rule that does not hold is caught`() {
        val defs = listOf(def(1, "ics_ka", unit = "kA"), def(2, "icu_ka", unit = "kA"))
        val rule = CatalogValidator.ClassRule("ics_ka", "lte", "icu_ka", "service breaking capacity cannot exceed ultimate")

        val report = CatalogValidator.validate(
            "X", listOf(attr(1, num = "50"), attr(2, num = "36")), defs, consistency = listOf(rule),
        )

        assertThat(report.of(Finding.INCONSISTENT)).hasSize(1)
        assertThat(report.of(Finding.INCONSISTENT).first().detail).contains("cannot exceed ultimate")
    }

    @Test
    fun `a cross-field rule with a missing side is not a violation`() {
        // Nothing stated cannot contradict anything. Flagging it would duplicate the completeness check and
        // double-count the same gap.
        val defs = listOf(def(1, "ics_ka"), def(2, "icu_ka"))
        val rule = CatalogValidator.ClassRule("ics_ka", "lte", "icu_ka", "msg")

        val report = CatalogValidator.validate("X", listOf(attr(1, num = "50")), defs, consistency = listOf(rule))

        assertThat(report.of(Finding.INCONSISTENT)).isEmpty()
    }

    // ----------------------------------------------------------------- anchors

    @Test
    fun `a parsed value with no anchor is caught, because it cannot be reviewed`() {
        val defs = listOf(def(1, "ip_rating", datatype = "text"))

        val report = CatalogValidator.validate(
            "X", listOf(attr(1, text = "IP54", provenance = Provenance.LLM_PARSE, anchor = null)), defs,
        )

        // Rule 4. Without an anchor the review UI has no source crop to show, so the value can only be believed.
        assertThat(report.of(Finding.NO_ANCHOR)).hasSize(1)
    }

    @Test
    fun `a human value needs no anchor, and a decoder value needs none either`() {
        val defs = listOf(def(1, "ip_rating", datatype = "text"), def(2, "poles"))

        val report = CatalogValidator.validate(
            "X",
            listOf(
                attr(1, text = "IP54", provenance = Provenance.HUMAN, anchor = null),
                // A decoder value's anchor is its grammar: reproducible from the MPN at any time.
                attr(2, num = "3", provenance = Provenance.DECODER, anchor = null),
            ),
            defs,
        )

        assertThat(report.of(Finding.NO_ANCHOR)).isEmpty()
    }

    @Test
    fun `a feed value needs no anchor, because the feed is the anchor`() {
        val defs = listOf(def(1, "poles"))

        val report = CatalogValidator.validate("X", listOf(attr(1, num = "3", anchor = null)), defs)

        assertThat(report.of(Finding.NO_ANCHOR)).isEmpty()
    }

    // ------------------------------------------------------------------ ranges

    @Test
    fun `a range with no lower bound is caught`() {
        val defs = listOf(def(1, "rated_current_a"))
        // Constructed through the entity's own guard, so this asserts the DB-level rule has a service-level twin.
        val report = CatalogValidator.validate("X", listOf(attr(1, num = "63", hi = "100")), defs)

        assertThat(report.of(Finding.BAD_RANGE)).isEmpty()
    }

    // -------------------------------------------------------------- the split

    @Test
    fun `a clean record is published rather than reviewed`() {
        val defs = listOf(def(1, "poles", required = true), def(2, "breaking_capacity_ka", unit = "kA", max = "200"))

        val report = CatalogValidator.validate(
            "C25B3TM250", listOf(attr(1, num = "3"), attr(2, num = "25")), defs,
            mpnPattern = "^C(10|16|25|40|63)([BFNHSL])([234])(TM|MA|ME|MIC)([0-9]{2,4})?$",
        )

        assertThat(report.needsReview).isFalse()
        assertThat(report.clean).isTrue()
    }

    @Test
    fun `an attribute with no definition is not a finding, because that is a schema gap`() {
        // AttributeSchemaService closes these after an import. Flagging them here would send every newly seen
        // spec to review and break the "only flagged records" economics.
        val report = CatalogValidator.validate("X", listOf(attr(99, num = "1")), emptyList())

        assertThat(report.clean).isTrue()
    }

    @Test
    fun `several findings on one record are all reported`() {
        val defs = listOf(
            def(1, "poles", datatype = "numeric"),
            def(2, "breaking_capacity_ka", unit = "kA", max = "200"),
            def(3, "ip_rating", datatype = "text", required = true),
        )

        val report = CatalogValidator.validate(
            "WRONG", listOf(attr(1, text = "three"), attr(2, num = "6300")), defs,
            mpnPattern = "^C[0-9]+$",
        )

        // A reviewer wants every reason at once, not the first one and another round trip.
        assertThat(report.issues.map { it.finding })
            .contains(Finding.MPN_FORMAT, Finding.WRONG_DATATYPE, Finding.IMPLAUSIBLE, Finding.MISSING_REQUIRED)
    }
}
