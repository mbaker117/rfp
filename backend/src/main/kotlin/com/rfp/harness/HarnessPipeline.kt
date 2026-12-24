package com.rfp.harness

import java.math.BigDecimal

/**
 * What the harness measures. Any pipeline that can turn a document into lines can be scored, which is the point:
 * P0's exit criterion is the harness running end-to-end on a **stub**, so the harness must not depend on the
 * real extraction existing yet.
 */
interface HarnessPipeline {

    /** A name for the report — which pipeline produced these numbers. */
    val name: String

    /** Capabilities this pipeline has. A fixture requiring one it lacks is reported unsupported, not failed. */
    val capabilities: Set<String> get() = emptySet()

    /**
     * Reads one fixture document and returns what it found. Throwing is a legitimate outcome and is recorded as
     * a pipeline error against that fixture — a harness that hides crashes measures nothing.
     */
    fun run(fixture: Fixture, document: ByteArray, format: String): PipelineOutput
}

/**
 * One pipeline's answer for one fixture.
 *
 * [costUsd] and [wallClockMs] are first-class, not an afterthought: §9 lists cost and wall-clock per tender
 * among the metrics, and §12 asks for the real figures. A quality number with no cost beside it cannot settle
 * whether a model is worth using.
 */
data class PipelineOutput(
    val lines: List<ExtractedLine>,
    /** Rows the pipeline saw and deliberately did not extract, keyed as the golden labels key them. */
    val skipped: List<String> = emptyList(),
    /** The text of each row skipped, for a pipeline that knows exactly which rows those were. */
    val skippedRows: List<String> = emptyList(),
    val costUsd: BigDecimal? = null,
    val wallClockMs: Long = 0,
)

/**
 * A line as a pipeline produced it. A deliberately small subset of the TenderLine contract: these are the
 * fields the harness can score against a golden label today. The full shape stays in
 * `/contracts/tender-line.schema.json`, and P2 widens what is scored as the pipeline starts filling it.
 */
data class ExtractedLine(
    val lineNo: String,
    val description: String? = null,
    val qty: Double? = null,
    val qtyUnit: String? = null,
    val attributes: Map<String, Any?> = emptyMap(),
    val className: String? = null,
    val equalAllowed: Boolean? = null,
    val inheritFrom: String? = null,
    val composite: Boolean = false,
    /**
     * Whether the pipeline flagged this line for review. This is the field the headline metric turns on: a line
     * that is wrong and **unflagged** is a false-confident answer, and §9 makes that rate the release gate.
     */
    val requiresHumanReview: Boolean = false,
)
