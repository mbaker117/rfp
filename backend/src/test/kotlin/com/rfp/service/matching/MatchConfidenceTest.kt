package com.rfp.service.matching

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.data.Offset
import org.junit.jupiter.api.Test

class MatchConfidenceTest {
    private val w = ConfidenceProperties()

    @Test
    fun `a signal that did not arise is left out, and one that did counts by its weight`() {
        assertThat(MatchConfidence.of(ConfidenceSignals(compliance = 1.0), w)).isEqualTo(1.0)
        assertThat(MatchConfidence.of(ConfidenceSignals(1.0, productClass = 0.0), w)).isCloseTo(0.35 / 0.55, Offset.offset(1e-9))
        assertThat(MatchConfidence.of(ConfidenceSignals(1.0, 1.0, margin = 0.0, rerank = 0.0), w)).isLessThan(w.autoThreshold)
        assertThat(MatchConfidence.of(ConfidenceSignals(1.0, 1.0, margin = 0.0, rerank = 1.0, taught = 1.0), w)).isGreaterThan(w.autoThreshold)
    }

    @Test
    fun `no number makes a line green unless everything is confirmed`() {
        fun route(product: Boolean = true, matched: Boolean = true, verdict: Answer? = Answer.COMPLIANT, confidence: Double = 1.0, complete: Boolean = true) = MatchConfidence.route(product, matched, verdict, confidence, complete, w)
        assertThat(route()).isEqualTo(Route.AUTO_SUGGESTED)
        assertThat(listOf(route(matched = false), route(verdict = Answer.UNVERIFIABLE), route(verdict = Answer.DEVIATION), route(confidence = 0.74), route(complete = false))).containsOnly(Route.NEEDS_REVIEW)
        assertThat(route(product = false, verdict = null)).isEqualTo(Route.NOT_FOUND)
        assertThat(Route.effective("auto_suggested", lineNeedsReview = true)).isEqualTo("needs_review")
        assertThat(Route.effective(null, lineNeedsReview = false)).describedAs("a result from before routes").isEqualTo("needs_review")
        assertThat(Route.effective("not_found", lineNeedsReview = true)).isEqualTo("not_found")
    }

    @Test
    fun `the bar is the lowest one that keeps wrong suggestions within the target`() {
        val judged = List(200) { Judged(0.9, true) } + List(10) { Judged(0.6, it % 2 == 0) } + List(20) { Judged(0.3, false) }
        val report = Calibration.report(judged)
        assertThat(report.let { Triple(it.threshold, it.above, it.enough) }).describedAs("five wrong in 210 is over 2%").isEqualTo(Triple(0.9, 200, true))
        assertThat(report.buckets.filter { it.judged > 0 }.map { Triple(it.from, it.judged, it.correct) }).containsExactly(Triple(0.3, 20, 0), Triple(0.6, 10, 5), Triple(0.9, 200, 200))
    }

    @Test
    fun `equal numbers stand or fall together, few judgements prove nothing, and a bad signal gets no bar`() {
        assertThat(Calibration.report(List(50) { Judged(0.8, it > 5) }).threshold).isNull()
        assertThat(Calibration.report(List(20) { Judged(1.0, true) }).let { it.threshold to it.enough }).isEqualTo(1.0 to false)
        assertThat(Calibration.report(emptyList()).let { it.threshold to it.enough }).isEqualTo(null to false)
    }
}
