package com.rfp.controller

import com.rfp.repository.CorrectionRepository
import com.rfp.repository.MatchDecisionRepository
import com.rfp.service.matching.*
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class MatchQuality(
    /** Suggestions a person has judged. */
    val judged: Int,
    val autoSuggested: Int, val autoOverturned: Int,
    /** §9's headline number: null until something was judged. */
    val falseConfidentRate: Double?,
    val target: Double, val currentThreshold: Double,
    val calibration: CalibrationReport,
    val corrections: Long, val correctionsByReason: Map<String, Int>,
)

/** How far the matcher's confidence can be trusted, measured on what people decided (§9). */
@RestController
@RequestMapping("/admin/match-quality")
class MatchQualityController(private val decisionRepo: MatchDecisionRepository, private val correctionRepo: CorrectionRepository, private val weights: ConfidenceProperties) {

    @GetMapping
    fun quality(): MatchQuality {
        val judged = decisionRepo.findAll().filter { it.confidence != null && it.suggestedProductId != null }
        val auto = judged.filter { it.route == Route.AUTO_SUGGESTED.code }
        val reasons = correctionRepo.countByReason().associate { it[0] as String to (it[1] as Number).toInt() }
        return MatchQuality(
            judged = judged.size, autoSuggested = auto.size, autoOverturned = auto.count { it.overturned },
            falseConfidentRate = if (auto.isEmpty()) null else auto.count { it.overturned }.toDouble() / auto.size,
            target = Calibration.TARGET, currentThreshold = weights.autoThreshold,
            calibration = Calibration.report(judged.map { Judged(it.confidence!!.toDouble(), !it.overturned) }),
            corrections = correctionRepo.count(), correctionsByReason = reasons,
        )
    }
}
