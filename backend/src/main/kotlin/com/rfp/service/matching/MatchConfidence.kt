package com.rfp.service.matching

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/** Where a line goes (§6.7). Nothing is sent to a client without a person's sign-off, whatever its route. */
enum class Route {
    /** Shown as the answer, with alternatives one click away. */
    AUTO_SUGGESTED,
    /** A person has to choose. */
    NEEDS_REVIEW,
    /** There is no product to offer, and the reason says why. */
    NOT_FOUND;

    val code: String get() = name.lowercase()

    companion object {
        /** The route as of now: a line whose requirement is still in doubt is not settled by a good match for it. */
        fun effective(stored: String?, lineNeedsReview: Boolean): String = when {
            stored == null || (stored == AUTO_SUGGESTED.code && lineNeedsReview) -> NEEDS_REVIEW.code
            else -> stored
        }
    }
}

/**
 * What the number is made of, each from 0 to 1. Null means the question did not arise: a product the line names has no
 * runner-up, and a model that is switched off has no opinion. Such a signal is left out, not counted as doubt.
 */
data class ConfidenceSignals(
    /** Share of the requirements confirmed. */
    val compliance: Double,
    /** How sure the kind of product is. */
    val productClass: Double? = null,
    /** How far the first product's words are ahead of the second's. */
    val margin: Double? = null,
    /** Whether the model agreed with the order found without it. */
    val rerank: Double? = null,
    /** The line names the product, or a person taught it. */
    val taught: Double? = null,
)

/** `rfp.matching.confidence`: the weights and the bar. Changing any of them needs the harness and [Calibration] again. */
@Component
@ConfigurationProperties(prefix = "rfp.matching.confidence")
open class ConfidenceProperties {
    var compliance: Double = 0.35
    var productClass: Double = 0.20
    var margin: Double = 0.15
    var rerank: Double = 0.15
    var taught: Double = 0.15
    /** At or above it a compliant match is suggested without asking. */
    var autoThreshold: Double = 0.75
}

/** M5 of §6.7: a transparent weighted mean. No model is asked how sure it is. */
object MatchConfidence {
    fun of(s: ConfidenceSignals, w: ConfidenceProperties): Double {
        val parts = listOfNotNull(s.compliance to w.compliance, s.productClass?.to(w.productClass), s.margin?.to(w.margin), s.rerank?.to(w.rerank), s.taught?.to(w.taught))
        val total = parts.sumOf { it.second }
        return if (total <= 0) 0.0 else (parts.sumOf { it.first.coerceIn(0.0, 1.0) * it.second } / total)
    }

    /** The number alone never makes a line green: everything has to be confirmed first. */
    fun route(hasProduct: Boolean, matched: Boolean, verdict: Answer?, confidence: Double, complete: Boolean, w: ConfidenceProperties): Route = when {
        !hasProduct -> Route.NOT_FOUND
        matched && verdict == Answer.COMPLIANT && complete && confidence >= w.autoThreshold -> Route.AUTO_SUGGESTED
        else -> Route.NEEDS_REVIEW
    }
}

/** One suggestion somebody judged: how sure the system was, and whether it was right. */
data class Judged(val confidence: Double, val correct: Boolean)

data class ConfidenceBucket(val from: Double, val to: Double, val judged: Int, val correct: Int)

/**
 * [threshold]: the lowest bar that would have kept wrong suggestions within the target, null when none does.
 * [enough]: whether there are enough judgements above it to believe that.
 */
data class CalibrationReport(val buckets: List<ConfidenceBucket>, val threshold: Double?, val above: Int, val wrongAbove: Int, val enough: Boolean)

/** Calibration of §6.7 and §9: a reliability table, and the bar it supports. It proposes; a person sets the bar. */
object Calibration {
    /** §9: at most 2% of confident suggestions overturned. */
    const val TARGET = 0.02
    /** With no error seen in n cases the true rate can still be 3/n (95%), so 2% takes 150 of them. */
    const val MIN_JUDGED = 150

    fun report(judged: List<Judged>, target: Double = TARGET): CalibrationReport {
        val buckets = (0 until 10).map { i ->
            val inside = judged.filter { (it.confidence * 10).toInt().coerceIn(0, 9) == i }
            ConfidenceBucket(i / 10.0, (i + 1) / 10.0, inside.size, inside.count { it.correct })
        }
        // Everything at one confidence goes in or out together, or the bar would depend on the order of equal numbers.
        val best = judged.map { it.confidence }.distinct().sorted().firstOrNull { bar -> judged.filter { it.confidence >= bar }.let { above -> above.count { !it.correct } <= above.size * target } }
        val above = if (best == null) emptyList() else judged.filter { it.confidence >= best }
        return CalibrationReport(buckets, best, above.size, above.count { !it.correct }, above.size >= MIN_JUDGED)
    }
}
