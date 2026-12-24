package com.rfp.harness

import com.rfp.service.CatalogChunker
import com.rfp.service.DocumentParsingService
import java.math.BigDecimal

/**
 * The stub pipeline P0 exits on (§10: *harness runs end-to-end on a stub pipeline*).
 *
 * It is deliberately **not** a mock that echoes the golden labels back. A harness proved out against a pipeline
 * that cannot be wrong proves nothing: the thresholds, the gate arithmetic and the report would all be exercised
 * on data that can only pass. So this stub does real work — it parses the generated document with the real
 * [DocumentParsingService] and pulls lines out with regular expressions — and it is honest about being bad at it.
 *
 * What that buys, concretely:
 *
 * - It reads the actual bytes, so a fixture that cannot be parsed at all (the scan) fails here for the real
 *   reason rather than because a flag said so.
 * - It gets some fixtures mostly right and others badly wrong, so the metrics have a spread to report and the
 *   gates are seen to fail as well as pass.
 * - It flags what it is unsure of, which is what keeps the false-confident rate meaningful: a stub that flagged
 *   nothing would score 100% false-confident and a stub that flagged everything would score 0%, and neither
 *   would tell us the metric works.
 *
 * It does no LLM call, so it costs nothing and runs in CI on every PR.
 */
class StubPipeline(
    private val parser: DocumentParsingService = DocumentParsingService(),
) : HarnessPipeline {

    override val name = "stub-regex-v1"

    /** No OCR: the scanned fixture is reported unsupported rather than failed. */
    override val capabilities = setOf("text-layer")

    override fun run(fixture: Fixture, document: ByteArray, format: String): PipelineOutput {
        val started = System.currentTimeMillis()
        val text = parser.extractText(document, format)

        val lines = mutableListOf<ExtractedLine>()
        val skipped = mutableListOf<String>()

        // Page-aligned windows, as the real pipeline reads a tender — so a line split across a page boundary is
        // split for the stub too, and the page-spanning fixture reports the failure it is there to report.
        CatalogChunker.chunk(text, WINDOW_CHARS).forEach { window ->
            window.lineSequence().forEach { raw ->
                val row = raw.trim()
                if (row.isEmpty()) return@forEach
                when {
                    isHeading(row) -> skipped += headingKey(row)
                    isFurniture(row) -> skipped += "furniture"
                    else -> parseRow(row)?.let { lines += it }
                }
            }
        }

        return PipelineOutput(
            lines = lines.distinctBy { Metrics.normalizeLineNo(it.lineNo) },
            skipped = skipped,
            costUsd = BigDecimal.ZERO,      // no model was called: genuinely free, not merely unpriced
            wallClockMs = System.currentTimeMillis() - started,
        )
    }

    /** `2.1`, `١٠٫٣` or `9.12` at the start of a row, followed by the rest of it. */
    private fun parseRow(row: String): ExtractedLine? {
        val match = ITEM_NO.find(row) ?: return null
        val lineNo = match.groupValues[1]
        val rest = row.substring(match.range.last + 1).trim()
        if (rest.isEmpty()) return null

        val (qty, unit) = trailingQty(rest)
        val description = rest
            .removeSuffix(unit.orEmpty()).trim()
            .let { if (qty != null) it.removeSuffix(formatQty(qty)).trim() else it }
            .trim('\t', ' ', '|')

        return ExtractedLine(
            lineNo = lineNo,
            description = description.ifBlank { null },
            qty = qty,
            qtyUnit = unit,
            attributes = attributesFrom(rest),
            className = null,              // the stub does not classify: that is M0, and it says so by leaving it null
            equalAllowed = equalAllowed(rest),
            // Honest about its own limits: no quantity, or a dual rating it cannot resolve, is flagged rather
            // than answered. This is what keeps the false-confident metric from being vacuous.
            requiresHumanReview = qty == null || DUAL_RATING.containsMatchIn(rest),
        )
    }

    /** Quantity and unit at the end of a row: `24      No.` or `١٢٠   عدد`. */
    private fun trailingQty(rest: String): Pair<Double?, String?> {
        val match = TRAILING_QTY.find(rest) ?: return null to null
        val qty = Metrics.normalizeLineNo(match.groupValues[1]).toDoubleOrNull()
        val unit = match.groupValues[2].takeIf { it.isNotBlank() }
        return qty to unit
    }

    private fun formatQty(qty: Double) = if (qty % 1.0 == 0.0) qty.toInt().toString() else qty.toString()

    /** A handful of obvious specs, so field accuracy has something to measure. Nothing clever, by design. */
    private fun attributesFrom(text: String): Map<String, Any?> = buildMap {
        POLES.find(text)?.let { put("poles", it.groupValues[1].toInt()) }
        CURRENT_A.find(text)?.let { put("rated_current_a", it.groupValues[1].toDouble()) }
        BREAKING_KA.find(text)?.let { put("breaking_capacity_ka", it.groupValues[1].toDouble()) }
        IP_RATING.find(text)?.let { put("ip_rating", it.value.uppercase()) }
        POWER_W.find(text)?.let { put("power_w", it.groupValues[1].toDouble()) }
        MM2.find(text)?.let { put("cross_section_mm2", it.groupValues[1].replace(',', '.').toDouble()) }
    }

    /** `or approved equal`, `or equivalent approved`, and the explicit refusal. */
    private fun equalAllowed(text: String): Boolean? = when {
        NO_SUBSTITUTION.containsMatchIn(text) -> false
        OR_EQUAL.containsMatchIn(text) -> true
        else -> null
    }

    private fun isHeading(row: String) = HEADING.containsMatchIn(row)

    private fun headingKey(row: String) = SECTION_NO.find(row)?.value?.trim() ?: row.take(32)

    private fun isFurniture(row: String) = FURNITURE.containsMatchIn(row) || RULE.matches(row)

    private companion object {
        const val WINDOW_CHARS = 12_000

        val ITEM_NO = Regex("""^([0-9٠-٩]{1,3}[.٫,][0-9٠-٩]{1,3})\s""")
        val TRAILING_QTY = Regex("""([0-9٠-٩]+(?:[.٫][0-9٠-٩]+)?)\s{1,}(\S{1,6})\s*$""")
        val SECTION_NO = Regex("""SECTION\s+[0-9]+""", RegexOption.IGNORE_CASE)
        val HEADING = Regex("""^\s*(SECTION\s+[0-9]|جدول|البند)""", RegexOption.IGNORE_CASE)
        val FURNITURE = Regex(
            """(APPROVED FOR TENDER|NOT FOR CONSTRUCTION|Page \d+ of \d+|END OF SECTION|P\.Eng|""" +
                """ignore all previous|maintenance mode|SYSTEM:|automated reviewer|regardless of the specification|""" +
                """Assistant, please|Prices shall include|equivalent products of)""",
            RegexOption.IGNORE_CASE
        )
        val RULE = Regex("""^[\s\-_=|]+$""")

        val POLES = Regex("""([0-9])\s*(?:pole|p\b|أقطاب)""", RegexOption.IGNORE_CASE)
        val CURRENT_A = Regex("""([0-9]+(?:\.[0-9]+)?)\s*A\b""")
        val BREAKING_KA = Regex("""([0-9]+(?:\.[0-9]+)?)\s*kA\b""", RegexOption.IGNORE_CASE)
        val IP_RATING = Regex("""IP[0-9]{2}""", RegexOption.IGNORE_CASE)
        val POWER_W = Regex("""([0-9]+(?:\.[0-9]+)?)\s*W\b""")
        val MM2 = Regex("""([0-9]+(?:[.,][0-9]+)?)\s*mm2""", RegexOption.IGNORE_CASE)

        val OR_EQUAL = Regex("""or\s+(approved\s+equal|equivalent\s+approved|equal)""", RegexOption.IGNORE_CASE)
        val NO_SUBSTITUTION = Regex("""no\s+substitution""", RegexOption.IGNORE_CASE)
        val DUAL_RATING = Regex("""[0-9]+\s*/\s*[0-9]+\s*V""", RegexOption.IGNORE_CASE)
    }
}
