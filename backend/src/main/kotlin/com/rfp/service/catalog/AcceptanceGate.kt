package com.rfp.service.catalog

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * §4.4's acceptance criteria, per principal, before a catalog goes live (P1.10).
 *
 * > - ≥95% of T0 SKUs classified; safety-critical attribute completeness ≥ target for the pilot class;
 * > - audited attribute error ≤1% on a random 100-record sample checked against source PDFs;
 * > - decoder pack (if any) passes its test suite;
 * > - datasheet link present for ≥90% of SKUs in the pilot class.
 *
 * Three of the four are computable from the database. **The audited attribute error is not** — §4.4 says
 * *"checked against source PDFs"*, by a person. This class therefore computes what it can, records what a human
 * audit found, and refuses to report a pass when no audit exists. That refusal is the point: a gate that reads
 * "3 of 4 criteria met, 1 unmeasured" as a pass is not a gate.
 */
object AcceptanceGate {

    /** §4.4's own numbers. The class-completeness target is per class, so it is supplied rather than assumed. */
    data class Thresholds(
        val minClassifiedPct: Double = 95.0,
        val maxAuditedErrorPct: Double = 1.0,
        val minDatasheetPct: Double = 90.0,
        /** §4.4: *"set per class, typically ≥90%"*. Null means no target has been set for this class yet. */
        val minRequiredAttributeCompletenessPct: Double? = 90.0,
    )

    /**
     * What a human audit of a random sample found. §4.4 fixes the sample at 100 records; a smaller one is
     * reported as insufficient rather than extrapolated, because an error rate from 12 records cannot
     * distinguish 1% from 8%.
     */
    data class Audit(
        val recordsChecked: Int,
        val attributesChecked: Int,
        val attributesWrong: Int,
        val auditedBy: String,
        val auditedAt: java.time.Instant,
    ) {
        val errorPct: Double
            get() = if (attributesChecked == 0) 0.0
            else BigDecimal(attributesWrong * 100.0 / attributesChecked).setScale(2, RoundingMode.HALF_UP).toDouble()
    }

    /** The counts the database can supply. */
    data class Counts(
        val t0Skus: Int,
        val classifiedSkus: Int,
        val skusInPilotClass: Int,
        val skusInPilotClassWithDatasheet: Int,
        /** Required attributes expected across the pilot class, and how many have a value. */
        val requiredAttributeSlots: Int,
        val requiredAttributeSlotsFilled: Int,
        val decoderPacksLoaded: List<String>,
        val decoderPacksRejected: List<String>,
    )

    data class Criterion(
        val name: String,
        /** Null when the criterion is not a percentage — which is not the same as not having been measured. */
        val value: Double?,
        val target: Double?,
        val passed: Boolean,
        val detail: String,
        /**
         * False only when nothing was *able* to measure this. Stated explicitly rather than inferred from a null
         * [value], because the decoder-suite criterion has no percentage and is nonetheless measured — inferring
         * it reported a passing catalog as having two unmeasured criteria.
         */
        val measured: Boolean = true,
    )

    data class Result(val principal: String, val criteria: List<Criterion>) {
        val passed: Boolean get() = criteria.all { it.passed }
        val unmeasured: List<Criterion> get() = criteria.filter { !it.measured }

        fun render(): String = buildString {
            appendLine("§4.4 acceptance — $principal")
            appendLine()
            criteria.forEach { c ->
                val mark = when {
                    !c.measured -> "  ?  "
                    c.passed -> " PASS"
                    else -> " FAIL"
                }
                appendLine("$mark  ${c.name.padEnd(42)} ${c.detail}")
            }
            appendLine()
            appendLine(
                when {
                    unmeasured.isNotEmpty() ->
                        "NOT LIVE — ${unmeasured.size} criterion(s) unmeasured: ${unmeasured.joinToString { it.name }}"
                    passed -> "ALL CRITERIA MET — this principal may go live"
                    else -> "NOT LIVE — ${criteria.count { !it.passed }} criterion(s) failed"
                }
            )
        }
    }

    fun evaluate(
        principal: String,
        counts: Counts,
        audit: Audit? = null,
        thresholds: Thresholds = Thresholds(),
    ): Result {
        val criteria = mutableListOf<Criterion>()

        val classifiedPct = pct(counts.classifiedSkus, counts.t0Skus)
        criteria += Criterion(
            name = "T0 SKUs classified",
            value = classifiedPct,
            target = thresholds.minClassifiedPct,
            // No SKUs is not 100% classified; it is nothing to classify, and calling it a pass would let an
            // empty catalog go live.
            passed = counts.t0Skus > 0 && classifiedPct != null && classifiedPct >= thresholds.minClassifiedPct,
            detail = if (counts.t0Skus == 0) "no T0 SKUs loaded"
            else "${counts.classifiedSkus}/${counts.t0Skus} = $classifiedPct% (target ≥${thresholds.minClassifiedPct}%)",
        )

        criteria += if (audit == null) {
            Criterion(
                name = "Audited attribute error",
                value = null,
                target = thresholds.maxAuditedErrorPct,
                // Unmeasured is not passed. §4.4 wants a person checking records against source PDFs, and
                // nothing in the database substitutes for that.
                passed = false,
                detail = "no audit recorded — §4.4 requires a human check of 100 records against source PDFs",
                measured = false,
            )
        } else if (audit.recordsChecked < AUDIT_SAMPLE) {
            Criterion(
                name = "Audited attribute error",
                value = audit.errorPct,
                target = thresholds.maxAuditedErrorPct,
                passed = false,
                detail = "only ${audit.recordsChecked} records audited; §4.4 fixes the sample at $AUDIT_SAMPLE " +
                    "(an error rate from so few cannot distinguish 1% from 8%)",
            )
        } else {
            Criterion(
                name = "Audited attribute error",
                value = audit.errorPct,
                target = thresholds.maxAuditedErrorPct,
                passed = audit.errorPct <= thresholds.maxAuditedErrorPct,
                detail = "${audit.attributesWrong}/${audit.attributesChecked} wrong = ${audit.errorPct}% " +
                    "(target ≤${thresholds.maxAuditedErrorPct}%), audited by ${audit.auditedBy}",
            )
        }

        criteria += Criterion(
            name = "Decoder pack suite",
            value = null,
            target = null,
            // Vacuously true with no packs, which is correct: §4.4 says "decoder pack (if any)".
            passed = counts.decoderPacksRejected.isEmpty(),
            detail = when {
                counts.decoderPacksRejected.isNotEmpty() ->
                    "rejected for failing its suite: ${counts.decoderPacksRejected.joinToString()}"
                counts.decoderPacksLoaded.isEmpty() -> "no decoder pack for this principal (not required)"
                else -> "passing: ${counts.decoderPacksLoaded.joinToString()}"
            },
        )

        val datasheetPct = pct(counts.skusInPilotClassWithDatasheet, counts.skusInPilotClass)
        criteria += Criterion(
            name = "Datasheet link in pilot class",
            value = datasheetPct,
            target = thresholds.minDatasheetPct,
            passed = counts.skusInPilotClass > 0 && datasheetPct != null && datasheetPct >= thresholds.minDatasheetPct,
            detail = if (counts.skusInPilotClass == 0) "no SKUs in the pilot class"
            else "${counts.skusInPilotClassWithDatasheet}/${counts.skusInPilotClass} = $datasheetPct% " +
                "(target ≥${thresholds.minDatasheetPct}%)",
        )

        thresholds.minRequiredAttributeCompletenessPct?.let { target ->
            val completeness = pct(counts.requiredAttributeSlotsFilled, counts.requiredAttributeSlots)
            criteria += Criterion(
                name = "Required-attribute completeness",
                value = completeness,
                target = target,
                passed = counts.requiredAttributeSlots > 0 && completeness != null && completeness >= target,
                detail = if (counts.requiredAttributeSlots == 0)
                    "no attributes are marked required for the pilot class — §4.4's safety-critical target " +
                        "cannot be measured until some are"
                else "${counts.requiredAttributeSlotsFilled}/${counts.requiredAttributeSlots} = $completeness% " +
                    "(target ≥$target%)",
            )
        }

        return Result(principal, criteria)
    }

    private fun pct(n: Int, d: Int): Double? =
        if (d == 0) null else BigDecimal(n * 100.0 / d).setScale(2, RoundingMode.HALF_UP).toDouble()

    /** §4.4: *"a random 100-record sample"*. */
    const val AUDIT_SAMPLE = 100
}
