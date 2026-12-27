package com.rfp.service.tender

import com.rfp.service.LlmResponse
import com.rfp.service.catalog.ValueNormalizer
import com.rfp.service.llm.BudgetExceededException
import com.rfp.service.tender.ReviewReason.*
import org.slf4j.LoggerFactory

/** Something about the document, rather than one line, that a person should know. */
data class ExtractionIssue(val kind: Kind, val message: String, val rows: List<Int> = emptyList(), val pages: List<Int> = emptyList()) {
    enum class Kind {
        PAGE_UNREAD, NUMBERING_GAP, NUMBER_REPEATED, COUNT_MISMATCH, INJECTION_ATTEMPT, BUDGET_EXHAUSTED;
        val code: String get() = name.lowercase()
    }
}

data class SkippedRow(val row: SourceRow, val reason: SkipReason)

data class TenderExtraction(
    val lines: List<TenderLineDraft>,
    val skipped: List<SkippedRow>,
    val issues: List<ExtractionIssue>,
    val windows: Int,
    val calls: Int,
)

/** Sends one prompt and returns the answer; production routes it to a model, the harness replays a recorded one. */
fun interface WindowReader {
    fun read(system: String, user: String): LlmResponse

    /** The second look of §5.1 E5: its own task, so that it can be routed to another model. */
    fun verify(system: String, user: String): LlmResponse = read(system, user)
}

/**
 * Stages E3 and E4 of §5.1. Shows the model numbered rows a window at a time and makes it account for every number.
 * Rows it leaves out are asked for once more; any still missing are turned into flagged lines by code. A row can
 * therefore be read wrongly, but it cannot disappear.
 */
class TenderInterpreter(
    private val classes: List<KnownClass>,
    private val windowRows: Int = 40,
    private val windowChars: Int = 12_000,
    private val confidenceFloor: Double = LineValidator.DEFAULT_CONFIDENCE_FLOOR,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val validator = LineValidator(classes, confidenceFloor)
    private val system = TenderPrompt.system(classes)

    /** Mutable state of one run: who claimed which row. */
    private inner class Run(val structure: TenderStructure, val reader: WindowReader) {
        val lines = mutableListOf<TenderLineDraft>()
        val skipped = structure.rows.filter { it.autoSkip != null }.map { SkippedRow(it, it.autoSkip!!) }.toMutableList()
        val issues = mutableListOf<ExtractionIssue>()
        var calls = 0

        fun window(rows: List<SourceRow>, context: List<SourceRow>) {
            var missing = take(rows, ask(rows, context, retry = false))
            if (missing.isNotEmpty()) {
                log.info("{} of {} rows were not accounted for; asking once more", missing.size, rows.size)
                missing = take(missing, ask(missing, context, retry = true))
            }
            missing.forEach { fallback(it, ROW_UNACCOUNTED) }
        }

        private fun ask(rows: List<SourceRow>, context: List<SourceRow>, retry: Boolean): WindowAnswer {
            calls++
            return WindowAnswerParser.parse(reader.read(system, TenderPrompt.user(rows, context, retry)).text)
        }

        /** Applies an answer to [rows] and returns the ones it did not account for (V1). */
        private fun take(rows: List<SourceRow>, answer: WindowAnswer): List<SourceRow> {
            val open = rows.associateBy { it.id }
            val claims = mutableMapOf<Int, Int>()
            val accepted = answer.lines.filter { line ->
                val cited = line.rows.map { open[it] }
                // Two item numbers in one line means an item was swallowed by its neighbour: treated as unread.
                val items = cited.mapNotNull { it?.itemNo }.distinct()
                (null !in cited && items.size <= 1).also { ok -> if (ok) line.rows.forEach { claims.merge(it, 1, Int::plus) } }
            }
            accepted.forEach { line ->
                val draft = validator.validate(line, line.rows.sorted().map { open.getValue(it) })
                lines += if (line.rows.any { claims.getValue(it) > 1 }) draft.flagged(ROW_CLAIMED_TWICE) else draft
            }
            val gone = claims.keys.toMutableSet()
            answer.skips.forEach { skip ->
                skip.rows.mapNotNull { open[it] }.filter { gone.add(it.id) }.forEach { row ->
                    // A row with an item number and a quantity is a requirement whatever the model, or the text in
                    // the document, says about it.
                    if (row.itemNo != null && Quantities.parse(row.value(ColumnRole.QTY)) != null) fallback(row, SKIP_OVERRULED)
                    else skipped += SkippedRow(row, skip.reason)
                }
            }
            return rows.filter { it.id !in gone }
        }

        /**
         * The budget ran out (§5.3): what was read is kept, and each unread item becomes a flagged line, so that the
         * proposal shows it as open rather than leaving it out.
         */
        fun stopEarly(open: List<SourceRow>, cause: BudgetExceededException) {
            val done = lines.flatMap { it.rows }.map { it.id }.toSet() + skipped.map { it.row.id }
            val unread = open.filter { it.id !in done }
            unread.filter { it.itemNo != null }.forEach { fallback(it, ROW_UNACCOUNTED) }
            issues += ExtractionIssue(
                ExtractionIssue.Kind.BUDGET_EXHAUSTED,
                "The budget of \$${cause.budgetUsd} for this tender ran out. ${unread.size} rows were not interpreted; the items among them are listed as printed.",
                unread.map { it.id },
            )
        }

        /** A line made by code alone: the printed text, the quantity from its column, and a flag. */
        fun fallback(row: SourceRow, reason: ReviewReason) {
            val bare = AnswerLine(listOf(row.id), null, null, null, null, null, emptyList(), null, null, emptyList(), emptyList(), null, false, emptyList())
            lines += validator.validate(bare, listOf(row)).flagged(reason)
        }
    }

    fun interpret(structure: TenderStructure, reader: WindowReader): TenderExtraction {
        val run = Run(structure, reader)
        val open = structure.open
        val windows = windows(open)
        for (range in windows) {
            try {
                run.window(open.subList(range.first, range.last + 1), open.subList(maxOf(0, range.first - CONTEXT_ROWS), range.first))
            } catch (e: BudgetExceededException) {
                run.stopEarly(open, e)
                break
            }
        }

        if (structure.unreadPages.isNotEmpty()) {
            val why = structure.unreadReason?.let { " ($it)" }.orEmpty()
            run.issues += ExtractionIssue(ExtractionIssue.Kind.PAGE_UNREAD, "Page(s) ${structure.unreadPages.joinToString()} could not be read$why. Any items there are missing.", pages = structure.unreadPages)
        }
        val attempts = open.filter { Injection.isAttempt(it.evidence) }
        if (attempts.isNotEmpty()) {
            run.issues += ExtractionIssue(ExtractionIssue.Kind.INJECTION_ATTEMPT, "The document contains text addressed to an automated reader. It was ignored.", attempts.map { it.id })
        }
        // Before inheritance is resolved, so that a line copying a value copies the confirmed one.
        val verifier = LineVerifier(classes, confidenceFloor)
        val verified = verifier.verify(run.lines.sortedBy { it.rows.first().id }, reader)
        val lines = finish(verified)
        run.issues += DocumentChecks.numbering(lines) + DocumentChecks.statedCounts(structure, lines)
        return TenderExtraction(lines, run.skipped.sortedBy { it.row.id }, run.issues, windows.size, run.calls + verifier.calls)
    }

    /** Windows end just before an item starts, so that an item printed over several rows is never cut in two. */
    internal fun windows(rows: List<SourceRow>): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = 0
        while (start < rows.size) {
            var end = start
            var chars = 0
            while (end < rows.size && end - start < windowRows && (end == start || chars + rows[end].evidence.length <= windowChars)) {
                chars += rows[end].evidence.length
                end++
            }
            if (end < rows.size) (end downTo start + 1).firstOrNull { rows[it].itemNo != null }?.let { end = it }
            out += start until end
            start = end
        }
        return out
    }

    /** V5: a number for every line, and what each inherits resolved by copying, never by asking. */
    private fun finish(drafts: List<TenderLineDraft>): List<TenderLineDraft> {
        val numbered = drafts.mapIndexed { i, line -> if (line.lineNo.isBlank()) line.copy(lineNo = "#${i + 1}") else line }
        val byNumber = numbered.groupBy { key(it.lineNo) }
        val lineOfRow = numbered.flatMap { line -> line.rows.map { it.id to line } }.toMap()
        val done = mutableMapOf<TenderLineDraft, TenderLineDraft>()

        fun resolve(line: TenderLineDraft, path: Set<TenderLineDraft>): TenderLineDraft {
            done[line]?.let { return it }
            // Merged and ditto cells: the structure already filled the values in, so only the source is recorded.
            val fromCells = line.rows.firstNotNullOfOrNull { it.inheritsFrom }?.let { lineOfRow[it] }?.takeIf { it !== line }
            val result = when {
                fromCells != null -> line.copy(inheritFrom = fromCells.lineNo)
                line.inheritFrom == null -> line
                // A claim the row's own words do not support is dropped: copying a neighbour's values on it would
                // invent requirements.
                !REFERENCE.containsMatchIn(line.evidence) -> line.copy(inheritFrom = null)
                else -> {
                    val parent = byNumber[key(line.inheritFrom)]?.singleOrNull()
                    if (parent == null || parent === line || parent in path) line.flagged(INHERIT_UNRESOLVED)
                    else inherit(line, resolve(parent, path + line))
                }
            }
            return result.also { done[line] = it }
        }
        return numbered.map { resolve(it, setOf(it)) }
    }

    private fun inherit(line: TenderLineDraft, parent: TenderLineDraft): TenderLineDraft {
        val own = line.attributes.map { it.name }.toSet()
        val className = line.className ?: parent.className
        val (attributes, misnamed) = validator.named(line.attributes + parent.attributes.filter { it.name !in own }.map { it.copy(inheritedFrom = parent.lineNo) }, className)
        val (canonical, reasons) = validator.canonical(attributes, className)
        return line.copy(
            description = "${parent.description}; ${line.description}",
            attributes = attributes,
            className = className,
            classConfidence = line.classConfidence ?: parent.classConfidence,
            brands = line.brands.ifEmpty { parent.brands },
            canonical = canonical,
            // The parent's doubts are now this line's too, except those about the parent's own quantity.
            reasons = line.reasons + misnamed + reasons + parent.reasons.intersect(INHERITED_DOUBTS),
        )
    }

    private companion object {
        const val CONTEXT_ROWS = 3
        val INHERITED_DOUBTS = setOf(VALUE_AMBIGUOUS, VALUE_NOT_IN_SPAN, VALUE_IMPLAUSIBLE, LOW_CONFIDENCE, REVERIFICATION_DISAGREED,
            READ_FROM_IMAGE, EQUAL_ALLOWED_AMBIGUOUS, UNIT_MISMATCH)
        val REFERENCE = Regex("""\b(as|same|similar|like|ditto|identical|per)\b|مثل|نفس|كالبند|كما|مماثل""", RegexOption.IGNORE_CASE)
        fun key(lineNo: String) = ValueNormalizer.latinDigits(lineNo).trim().trimEnd('.', ')').lowercase()
    }
}

/** V4 of §5.1: the document's own numbering and stated counts, compared with what was found. */
object DocumentChecks {

    fun numbering(lines: List<TenderLineDraft>): List<ExtractionIssue> {
        val numbers = lines.mapNotNull { line -> NUMBER.matchEntire(ValueNormalizer.latinDigits(line.lineNo).trim().trimEnd('.', ')'))?.let { it.groupValues[1] to it.groupValues[2].toInt() } }
        val issues = mutableListOf<ExtractionIssue>()
        numbers.groupBy({ it.first }, { it.second }).forEach { (prefix, found) ->
            val present = found.toSet()
            val gaps = (present.min()..present.max()).filter { it !in present }
            // A bill numbered 10, 20, 30 has no gaps worth reporting.
            if (gaps.isNotEmpty() && gaps.size < present.size) {
                issues += ExtractionIssue(ExtractionIssue.Kind.NUMBERING_GAP, "Possible missing rows: no item ${gaps.take(20).joinToString { prefix + it }}")
            }
            val repeated = found.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            // Bills that restart at 1 in every section repeat nearly everything, which says nothing.
            if (repeated.isNotEmpty() && repeated.size * 2 < present.size) {
                issues += ExtractionIssue(ExtractionIssue.Kind.NUMBER_REPEATED, "Item number used more than once: ${repeated.sorted().joinToString { prefix + it }}")
            }
        }
        return issues
    }

    fun statedCounts(structure: TenderStructure, lines: List<TenderLineDraft>): List<ExtractionIssue> {
        val itemRows = lines.flatMap { it.rows }.map { it.id }.toSet()
        val stated = structure.rows.filter { it.id !in itemRows }.mapNotNull { row -> COUNT.find(ValueNormalizer.latinDigits(row.rawText))?.let { row to it.groupValues[2].toInt() } }
        return stated.mapIndexedNotNull { i, (row, count) ->
            val until = stated.getOrNull(i + 1)?.first?.id ?: Int.MAX_VALUE
            val found = lines.count { it.rows.first().id in (row.id + 1) until until }
            if (found == count) null
            else ExtractionIssue(ExtractionIssue.Kind.COUNT_MISMATCH, "\"${row.rawText.take(80)}\" states $count items; $found were found", listOf(row.id))
        }
    }

    private val NUMBER = Regex("""((?:[A-Za-z]{0,3}\d*[./-])*)(\d{1,4})""")
    private val COUNT = Regex("""\b(bill|section|part|schedule)\b.*?\b(\d{1,4})\s+(items|lines)\b""", RegexOption.IGNORE_CASE)
}
