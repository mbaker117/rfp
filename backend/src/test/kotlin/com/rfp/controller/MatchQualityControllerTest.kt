package com.rfp.controller

import com.rfp.domain.MatchDecision
import com.rfp.repository.CorrectionRepository
import com.rfp.repository.MatchDecisionRepository
import com.rfp.service.matching.ConfidenceProperties
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MatchQualityControllerTest {
    private val decisions = mockk<MatchDecisionRepository>()
    private val corrections = mockk<CorrectionRepository> { every { count() } returns 3; every { countByReason() } returns listOf(arrayOf("price", 1L), arrayOf("attr_mismatch", 2L)) }
    private fun decision(route: String, confidence: Float?, overturned: Boolean = false) = MatchDecision(lineId = 1, outcome = "product", productId = 1, userId = 1, suggestedProductId = 1, confidence = confidence, route = route, overturned = overturned)

    @Test
    fun `the headline is the share of confident suggestions people overturned`() {
        every { decisions.findAll() } returns List(9) { decision("auto_suggested", 0.9f) } + decision("auto_suggested", 0.8f, true) + decision("needs_review", 0.5f, true) + decision("needs_review", null)
        val q = MatchQualityController(decisions, corrections, ConfidenceProperties()).quality()
        assertThat(listOf(q.judged, q.autoSuggested, q.autoOverturned)).containsExactly(11, 10, 1)
        assertThat(q.falseConfidentRate).isEqualTo(0.1)
        assertThat(q.calibration.enough).isFalse()
        assertThat(q.correctionsByReason).containsEntry("attr_mismatch", 2)
    }

    @Test
    fun `with nothing judged there is no rate, rather than a perfect one`() {
        every { decisions.findAll() } returns emptyList()
        assertThat(MatchQualityController(decisions, corrections, ConfidenceProperties()).quality().falseConfidentRate).isNull()
    }
}
