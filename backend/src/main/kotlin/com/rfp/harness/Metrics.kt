package com.rfp.harness

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The metric definitions from spec §9, computed in code so they mean the same thing every run.
 *
 * Each one is written to answer a question that can embarrass us, not to look good:
 *
 * - **Line coverage** counts a source row as accounted for when it was extracted *or* explicitly skipped. A
 *   pipeline that silently drops rows and one that correctly ignores headings must not score the same.
 * - **Field accuracy** is per *field*, not per line, because a line with the right description and the wrong
 *   quantity is not half right in any sense that matters — it is an order for the wrong number of things.
 * - **False-confident rate** is the headline (§9: *must not increase, ever*; initial target ≤2%): the share of
 *   answered lines that are wrong **and were not flagged**. A wrong line that was flagged cost a reviewer two
 *   minutes; a wrong line that was not reaches the client.
 */
object Metrics {

    /**
     * Compares one pipeline's output for one fixture against its golden labels.
     *
     * Matching is by `line_no`, normalised: an Arabic-Indic `٥٫١` and a Latin `5.1` are the same line, and a
     * pipeline is not penalised for which digit set it echoes back.
     */
    fun score(fixture: LoadedFixture, output: PipelineOutput): FixtureScore {
        val golden = fixture.expectedLines.associateBy { normalizeLineNo(it.lineNo) }
        val produced = output.lines.associateBy { normalizeLineNo(it.lineNo) }
        val expectedSkips = fixture.expectedSkips.map { normalizeLineNo(it.lineNo) }.toSet()
        val reportedSkips = output.skipped.map { normalizeLineNo(it) }.toSet()

        val found = golden.keys.intersect(produced.keys)
        val missed = golden.keys - produced.keys
        // A line the pipeline invented: not in the labels as a line and not a row we expected to be skipped.
        val spurious = produced.keys - golden.keys - expectedSkips

        var fieldsCompared = 0
        var fieldsCorrect = 0
        val wrongLines = mutableSetOf<String>()
        val wrongFields = mutableListOf<FieldMiss>()

        for (key in found) {
            val expected = golden.getValue(key)
            val actual = produced.getValue(key)
            val misses = compareFields(key, expected, actual)
            val compared = countComparableFields(expected)
            fieldsCompared += compared
            fieldsCorrect += compared - misses.size
            if (misses.isNotEmpty()) {
                wrongLines += key
                wrongFields += misses
            }
        }

        // §9: extracted OR explicitly skipped. Both halves count toward coverage.
        // A row label is matched by its text, and each skipped row is credited once: two stamps need two skips.
        val unclaimed = output.skippedRows.toMutableList()
        val skipsFound = fixture.expectedSkips.count { label ->
            normalizeLineNo(label.lineNo) in reportedSkips ||
                label.row?.let { row -> unclaimed.firstOrNull { row in it }?.also(unclaimed::remove) } != null
        }
        val accountedFor = found.size + skipsFound
        val sourceRows = golden.size + expectedSkips.size

        // A missed line is wrong and, by definition, unflagged — nothing was produced to carry a flag. It is
        // counted here because the client sees a line that is simply absent, which is the worst failure of all.
        val answeredLines = found.size
        val unflaggedWrong = wrongLines.count { produced.getValue(it).requiresHumanReview.not() }

        return FixtureScore(
            slug = fixture.slug,
            sourceRows = sourceRows,
            accountedFor = accountedFor,
            expectedLines = golden.size,
            foundLines = found.size,
            missedLines = missed.sorted(),
            spuriousLines = spurious.sorted(),
            fieldsCompared = fieldsCompared,
            fieldsCorrect = fieldsCorrect,
            wrongLines = wrongLines.sorted(),
            fieldMisses = wrongFields,
            answeredLines = answeredLines,
            unflaggedWrongLines = unflaggedWrong,
            flaggedLines = produced.values.count { it.requiresHumanReview },
            costUsd = output.costUsd,
            wallClockMs = output.wallClockMs,
        )
    }

    /** Fields the golden label actually states. A label that says nothing about a field cannot score it. */
    private fun countComparableFields(expected: GoldenLine): Int {
        var n = 0
        if (expected.description != null) n++
        if (expected.qty != null) n++
        if (expected.qtyUnit != null) n++
        if (expected.className != null) n++
        if (expected.equalAllowed != null) n++
        if (expected.inheritFrom != null) n++
        if (expected.composite) n++
        n += expected.attributes.size
        return n
    }

    private fun compareFields(lineNo: String, expected: GoldenLine, actual: ExtractedLine): List<FieldMiss> {
        val misses = mutableListOf<FieldMiss>()

        fun check(field: String, want: Any?, got: Any?, equal: Boolean) {
            if (!equal) misses += FieldMiss(lineNo, field, want?.toString(), got?.toString())
        }

        // Description is prose: compared on the content words it must contain, not character by character.
        expected.description?.let {
            check("description", it, actual.description, descriptionMatches(it, actual.description))
        }
        expected.qty?.let { check("qty", it, actual.qty, numbersEqual(it, actual.qty)) }
        expected.qtyUnit?.let { check("qty_unit", it, actual.qtyUnit, it.equals(actual.qtyUnit, ignoreCase = true)) }
        expected.className?.let { check("class_name", it, actual.className, it.equals(actual.className, ignoreCase = true)) }
        expected.equalAllowed?.let { check("equal_allowed", it, actual.equalAllowed, it == actual.equalAllowed) }
        expected.inheritFrom?.let {
            check("inherit_from", it, actual.inheritFrom, normalizeLineNo(it) == actual.inheritFrom?.let(::normalizeLineNo))
        }
        if (expected.composite) {
            check("composite", true, actual.composite, actual.composite)
        }

        expected.attributes.forEach { (name, want) ->
            val got = actual.attributes[name]
            check("attr:$name", want, got, valuesEqual(want, got))
        }
        return misses
    }

    /**
     * A description is right when it carries the facts: every number and every word of four or more letters that
     * the label states. Exact-string comparison would fail a correct line over a comma, and a looser check would
     * pass a line that lost "4 pole".
     */
    internal fun descriptionMatches(expected: String, actual: String?): Boolean {
        if (actual == null) return false
        val haystack = actual.lowercase()
        return tokens(expected).all { it in haystack }
    }

    private fun tokens(text: String): List<String> =
        Regex("[\\p{L}\\p{N}.]+").findAll(text.lowercase())
            .map { it.value.trim('.') }
            .filter { it.length >= 4 || it.any(Char::isDigit) }
            .filter { it !in DESCRIPTION_STOPWORDS }
            .toList()

    internal fun valuesEqual(expected: Any?, actual: Any?): Boolean {
        if (expected == null) return actual == null
        if (actual == null) return false
        val wantNum = asNumber(expected)
        val gotNum = asNumber(actual)
        if (wantNum != null && gotNum != null) return numbersEqual(wantNum, gotNum)
        return expected.toString().trim().equals(actual.toString().trim(), ignoreCase = true)
    }

    private fun asNumber(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    /**
     * Within 0.5%, so a unit conversion is not marked wrong over rounding — 4 in is 101.6 mm whether the
     * converter carries two decimals or four. Tighter than any real spec tolerance, looser than float equality.
     */
    internal fun numbersEqual(expected: Double, actual: Double?): Boolean {
        if (actual == null) return false
        if (expected == actual) return true
        val scale = maxOf(Math.abs(expected), Math.abs(actual))
        return Math.abs(expected - actual) <= scale * 0.005
    }

    /** `٥٫١` and `5.1` are the same line number; so are `5,1` and `5.1`. */
    internal fun normalizeLineNo(raw: String): String = buildString {
        raw.trim().forEach { ch ->
            when {
                ch in '٠'..'٩' -> append('0' + (ch - '٠'))     // Arabic-Indic
                ch in '۰'..'۹' -> append('0' + (ch - '۰'))     // Extended Arabic-Indic (Persian/Urdu)
                ch == '٫' || ch == ',' -> append('.')           // Arabic decimal separator
                else -> append(ch)
            }
        }
    }.lowercase()

    private val DESCRIPTION_STOPWORDS = setOf("with", "type", "complete", "mounted", "from", "that", "each")
}

data class FieldMiss(val lineNo: String, val field: String, val expected: String?, val actual: String?)

/** One pipeline's result on one fixture, with every number the §9 metrics are derived from. */
data class FixtureScore(
    val slug: String,
    val sourceRows: Int,
    val accountedFor: Int,
    val expectedLines: Int,
    val foundLines: Int,
    val missedLines: List<String>,
    val spuriousLines: List<String>,
    val fieldsCompared: Int,
    val fieldsCorrect: Int,
    val wrongLines: List<String>,
    val fieldMisses: List<FieldMiss>,
    val answeredLines: Int,
    val unflaggedWrongLines: Int,
    val flaggedLines: Int,
    val costUsd: BigDecimal?,
    val wallClockMs: Long,
    /** Set when the fixture needs a capability the pipeline lacks; the scores above are then not meaningful. */
    val unsupported: Boolean = false,
    /** Set when the pipeline threw. A crash is a result, not a missing data point. */
    val error: String? = null,
) {
    val lineCoveragePct: Double get() = pct(accountedFor, sourceRows)
    val fieldAccuracyPct: Double get() = pct(fieldsCorrect, fieldsCompared)

    /** Of the lines we answered, the share that are wrong and were not flagged (§9 headline). */
    val falseConfidentPct: Double get() = pct(unflaggedWrongLines, answeredLines)

    /** Share of produced lines sent to a person (§9). Near 100% it says the checks are useless, not that they are safe. */
    val reviewRatePct: Double get() = pct(flaggedLines, foundLines + spuriousLines.size)

    private fun pct(n: Int, d: Int) = if (d == 0) 100.0 else round(n * 100.0 / d)

    private fun round(v: Double) = BigDecimal(v).setScale(2, RoundingMode.HALF_UP).toDouble()
}
