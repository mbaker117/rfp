package com.rfp.service.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * §4.4's per-principal acceptance gate (P1.10).
 *
 * The behaviour worth testing hardest is what the gate does when it *cannot* measure something. A gate that
 * reads "three of four criteria met, one unmeasured" as a pass is not a gate, and the one criterion that cannot
 * be computed — the audited attribute error — is the one that actually checks whether the catalog is true.
 */
class AcceptanceGateTest {

    private fun counts(
        t0: Int = 1000,
        classified: Int = 980,
        pilot: Int = 400,
        withDatasheet: Int = 380,
        requiredSlots: Int = 800,
        requiredFilled: Int = 760,
        rejectedPacks: List<String> = emptyList(),
    ) = AcceptanceGate.Counts(
        t0Skus = t0,
        classifiedSkus = classified,
        skusInPilotClass = pilot,
        skusInPilotClassWithDatasheet = withDatasheet,
        requiredAttributeSlots = requiredSlots,
        requiredAttributeSlotsFilled = requiredFilled,
        decoderPacksLoaded = listOf("Schneider Electric/ComPacT NSX@1.0"),
        decoderPacksRejected = rejectedPacks,
    )

    private fun audit(wrong: Int = 4, checked: Int = 800, records: Int = 100) = AcceptanceGate.Audit(
        recordsChecked = records,
        attributesChecked = checked,
        attributesWrong = wrong,
        auditedBy = "pilot sales engineer",
        auditedAt = Instant.now(),
    )

    @Test
    fun `with no audit the gate does not pass, however good the computable numbers are`() {
        val result = AcceptanceGate.evaluate("Schneider Electric", counts(), audit = null)

        assertThat(result.passed).isFalse()
        assertThat(result.unmeasured).hasSize(1)
        assertThat(result.unmeasured.single().name).isEqualTo("Audited attribute error")
        assertThat(result.render()).contains("NOT LIVE", "unmeasured")
    }

    @Test
    fun `a full pass requires all four criteria, audit included`() {
        val result = AcceptanceGate.evaluate("Schneider Electric", counts(), audit = audit(wrong = 4, checked = 800))

        // 4/800 = 0.5%, inside §4.4's 1%.
        assertThat(result.passed).isTrue()
        assertThat(result.render()).contains("ALL CRITERIA MET")
    }

    @Test
    fun `an audit of fewer than a hundred records is not accepted`() {
        val result = AcceptanceGate.evaluate("X", counts(), audit = audit(wrong = 0, checked = 60, records = 12))

        // An error rate from 12 records cannot distinguish 1% from 8%, so a clean small sample is not evidence.
        assertThat(result.passed).isFalse()
        assertThat(result.criteria.single { it.name == "Audited attribute error" }.detail)
            .contains("cannot distinguish")
    }

    @Test
    fun `an audit over the error threshold fails`() {
        val result = AcceptanceGate.evaluate("X", counts(), audit = audit(wrong = 16, checked = 800))

        assertThat(result.criteria.single { it.name == "Audited attribute error" }.passed).isFalse()
        assertThat(result.passed).isFalse()
    }

    @Test
    fun `an empty catalog is not a hundred percent classified`() {
        val result = AcceptanceGate.evaluate("X", counts(t0 = 0, classified = 0), audit = audit())

        // Nothing to classify is not success. Treating 0/0 as a pass would let an empty catalog go live.
        assertThat(result.criteria.single { it.name == "T0 SKUs classified" }.passed).isFalse()
        assertThat(result.criteria.single { it.name == "T0 SKUs classified" }.detail).contains("no T0 SKUs loaded")
    }

    @Test
    fun `classification just below the threshold fails`() {
        val result = AcceptanceGate.evaluate("X", counts(t0 = 1000, classified = 949), audit = audit())

        assertThat(result.criteria.single { it.name == "T0 SKUs classified" }.value).isEqualTo(94.9)
        assertThat(result.criteria.single { it.name == "T0 SKUs classified" }.passed).isFalse()
    }

    @Test
    fun `a rejected decoder pack fails the gate`() {
        val result = AcceptanceGate.evaluate(
            "X", counts(rejectedPacks = listOf("Someone/Broken@1.0")), audit = audit(),
        )

        assertThat(result.criteria.single { it.name == "Decoder pack suite" }.passed).isFalse()
        assertThat(result.criteria.single { it.name == "Decoder pack suite" }.detail).contains("failing its suite")
    }

    @Test
    fun `no decoder pack at all is not a failure, because §4_4 says if any`() {
        val noPacks = counts().copy(decoderPacksLoaded = emptyList())

        val result = AcceptanceGate.evaluate("X", noPacks, audit = audit())

        assertThat(result.criteria.single { it.name == "Decoder pack suite" }.passed).isTrue()
        assertThat(result.criteria.single { it.name == "Decoder pack suite" }.detail).contains("not required")
    }

    @Test
    fun `datasheet coverage below ninety percent fails`() {
        val result = AcceptanceGate.evaluate("X", counts(pilot = 400, withDatasheet = 300), audit = audit())

        assertThat(result.criteria.single { it.name == "Datasheet link in pilot class" }.value).isEqualTo(75.0)
        assertThat(result.passed).isFalse()
    }

    @Test
    fun `completeness cannot be measured when nothing is marked required, and that is reported`() {
        val result = AcceptanceGate.evaluate("X", counts(requiredSlots = 0, requiredFilled = 0), audit = audit())

        val criterion = result.criteria.single { it.name == "Required-attribute completeness" }
        assertThat(criterion.passed).isFalse()
        // Silence here would look like success while the safety-critical attributes were simply never named.
        assertThat(criterion.detail).contains("cannot be measured until some are")
    }

    @Test
    fun `a class with no completeness target set skips that criterion rather than inventing one`() {
        val result = AcceptanceGate.evaluate(
            "X", counts(), audit = audit(),
            thresholds = AcceptanceGate.Thresholds(minRequiredAttributeCompletenessPct = null),
        )

        assertThat(result.criteria.map { it.name }).doesNotContain("Required-attribute completeness")
        assertThat(result.passed).isTrue()
    }

    @Test
    fun `the report names every criterion and its number`() {
        val rendered = AcceptanceGate.evaluate("Schneider Electric", counts(), audit = audit()).render()

        assertThat(rendered).contains(
            "T0 SKUs classified", "Audited attribute error", "Decoder pack suite",
            "Datasheet link in pilot class", "Required-attribute completeness",
        )
        assertThat(rendered).contains("Schneider Electric")
    }
}
