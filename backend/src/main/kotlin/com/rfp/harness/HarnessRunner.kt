package com.rfp.harness

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * Runs every fixture through a pipeline and reports the §9 metrics (P0.5).
 *
 * The gates are the reason this exists. §10 says phases are *gated by harness numbers, not vibes*, and §9 says
 * the false-confident rate **must not increase, ever** — so the runner does not merely print numbers, it
 * returns a pass/fail against thresholds that CI can block a merge on.
 */
class HarnessRunner(
    private val loader: FixtureLoader = FixtureLoader(),
    private val workDir: Path = Path.of("target", "harness"),
) {
    private val mapper = JsonMapper.builder()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .build()
        .registerKotlinModule()

    fun run(pipeline: HarnessPipeline, gates: Gates = Gates()): HarnessReport {
        val fixtures = loader.load()
        require(fixtures.isNotEmpty()) { "No fixtures found under ${loader.javaClass.simpleName}'s root" }

        val scores = fixtures.map { loaded -> scoreOne(pipeline, loaded) }
        return HarnessReport(
            pipeline = pipeline.name,
            runAt = Instant.now().toString(),
            scores = scores,
            gates = gates,
        )
    }

    private fun scoreOne(pipeline: HarnessPipeline, loaded: LoadedFixture): FixtureScore {
        val missing = loaded.fixture.requires - pipeline.capabilities
        if (missing.isNotEmpty()) {
            // Unsupported, not failed. Scoring it as a failure would make the number meaningless every run, and
            // a meaningless red number is one people learn to tune around.
            return emptyScore(loaded).copy(unsupported = true, error = "requires ${missing.joinToString()}")
        }

        val (bytes, ext) = FixtureDocuments.bytesFor(loaded.fixture)
        // Written out as well, so a failing fixture can be opened and looked at rather than argued about.
        runCatching { FixtureDocuments.materialize(loaded.fixture, workDir.resolve(loaded.slug)) }

        val started = System.currentTimeMillis()
        return try {
            val output = pipeline.run(loaded.fixture, bytes, ext)
            val elapsed = if (output.wallClockMs > 0) output.wallClockMs else System.currentTimeMillis() - started
            Metrics.score(loaded, output.copy(wallClockMs = elapsed))
        } catch (e: Exception) {
            emptyScore(loaded).copy(
                error = "${e.javaClass.simpleName}: ${e.message}",
                wallClockMs = System.currentTimeMillis() - started,
            )
        }
    }

    private fun emptyScore(loaded: LoadedFixture) = FixtureScore(
        slug = loaded.slug,
        sourceRows = loaded.golden.size,
        accountedFor = 0,
        expectedLines = loaded.expectedLines.size,
        foundLines = 0,
        missedLines = loaded.expectedLines.map { Metrics.normalizeLineNo(it.lineNo) }.sorted(),
        spuriousLines = emptyList(),
        fieldsCompared = 0,
        fieldsCorrect = 0,
        wrongLines = emptyList(),
        fieldMisses = emptyList(),
        answeredLines = 0,
        unflaggedWrongLines = 0,
        flaggedLines = 0,
        costUsd = null,
        wallClockMs = 0,
    )

    /** Writes the machine-readable report next to the generated documents, for CI to upload and diff. */
    fun writeJson(report: HarnessReport, to: Path = workDir.resolve("report.json")): Path {
        Files.createDirectories(to.parent)
        Files.writeString(to, mapper.writeValueAsString(report))
        return to
    }
}

/**
 * Release gates (§9, §12). Defaults are the spec's own numbers where it gives them and deliberately absent
 * where it does not: §9 sets the false-confident target at ≤2% and §10/P2 sets line coverage at ≥99%, while
 * field accuracy is "≥ target" with the target to be set from real tenders — so it defaults to 0 and is a
 * reporting number until P2 measures one.
 *
 * `maxCostUsdPerFixture` is null by default for the same reason: a cost gate invented before anything was
 * measured would either never fire or block real work.
 */
data class Gates(
    val minLineCoveragePct: Double = 99.0,
    val maxFalseConfidentPct: Double = 2.0,
    val minFieldAccuracyPct: Double = 0.0,
    val maxCostUsdPerFixture: BigDecimal? = null,
    /** A pipeline crash on any fixture fails the run regardless of the averages. */
    val allowErrors: Boolean = false,
)

data class HarnessReport(
    val pipeline: String,
    val runAt: String,
    val scores: List<FixtureScore>,
    val gates: Gates,
) {
    /** Fixtures that were actually measured: unsupported ones are excluded from every aggregate. */
    val scored: List<FixtureScore> get() = scores.filterNot { it.unsupported }

    val unsupported: List<FixtureScore> get() = scores.filter { it.unsupported }

    val errored: List<FixtureScore> get() = scored.filter { it.error != null }

    val lineCoveragePct: Double get() = weighted(scored.sumOf { it.accountedFor }, scored.sumOf { it.sourceRows })

    val fieldAccuracyPct: Double get() = weighted(scored.sumOf { it.fieldsCorrect }, scored.sumOf { it.fieldsCompared })

    /** Pooled across fixtures rather than averaged per fixture: one bad fixture must not be diluted by nine good ones. */
    val falseConfidentPct: Double
        get() = weighted(scored.sumOf { it.unflaggedWrongLines }, scored.sumOf { it.answeredLines })

    val reviewRatePct: Double
        get() = weighted(scored.sumOf { it.flaggedLines }, scored.sumOf { it.foundLines + it.spuriousLines.size })

    val totalCostUsd: BigDecimal
        get() = scored.mapNotNull { it.costUsd }.fold(BigDecimal.ZERO, BigDecimal::add)

    /** True when any scored fixture ran on an unpriced model, so the cost above is a floor and not the figure. */
    val costIncomplete: Boolean get() = scored.any { it.error == null && it.costUsd == null }

    val wallClockMs: Long get() = scored.sumOf { it.wallClockMs }

    val failures: List<String>
        get() = buildList {
            if (!gates.allowErrors && errored.isNotEmpty()) {
                add("${errored.size} fixture(s) errored: " + errored.joinToString { "${it.slug} (${it.error})" })
            }
            if (lineCoveragePct < gates.minLineCoveragePct) {
                add("line coverage $lineCoveragePct% < ${gates.minLineCoveragePct}%")
            }
            if (falseConfidentPct > gates.maxFalseConfidentPct) {
                add("false-confident rate $falseConfidentPct% > ${gates.maxFalseConfidentPct}% (§9 headline gate)")
            }
            if (fieldAccuracyPct < gates.minFieldAccuracyPct) {
                add("field accuracy $fieldAccuracyPct% < ${gates.minFieldAccuracyPct}%")
            }
            gates.maxCostUsdPerFixture?.let { cap ->
                scored.filter { (it.costUsd ?: BigDecimal.ZERO) > cap }
                    .forEach { add("${it.slug} cost \$${it.costUsd} > \$$cap") }
            }
        }

    val passed: Boolean get() = failures.isEmpty()

    /** The report a human reads in CI output. */
    fun render(): String = buildString {
        appendLine("Harness: $pipeline   ($runAt)")
        appendLine()
        appendLine(
            "%-24s %9s %9s %9s %9s %7s %7s %9s".format(
                "fixture", "coverage", "fields", "false-cf", "review", "missed", "spuriou", "ms"
            )
        )
        appendLine("-".repeat(92))
        scores.forEach { s ->
            if (s.unsupported) {
                appendLine("%-24s %9s   %s".format(s.slug, "SKIP", s.error))
            } else if (s.error != null) {
                appendLine("%-24s %9s   %s".format(s.slug, "ERROR", s.error))
            } else {
                appendLine(
                    "%-24s %8.2f%% %8.2f%% %8.2f%% %8.2f%% %7d %7d %9d".format(
                        s.slug, s.lineCoveragePct, s.fieldAccuracyPct, s.falseConfidentPct, s.reviewRatePct,
                        s.missedLines.size, s.spuriousLines.size, s.wallClockMs
                    )
                )
            }
        }
        appendLine("-".repeat(92))
        appendLine(
            "%-24s %8.2f%% %8.2f%% %8.2f%% %8.2f%% %7d %7d %9d".format(
                "TOTAL (%d scored)".format(scored.size), lineCoveragePct, fieldAccuracyPct, falseConfidentPct, reviewRatePct,
                scored.sumOf { it.missedLines.size }, scored.sumOf { it.spuriousLines.size }, wallClockMs
            )
        )
        if (unsupported.isNotEmpty()) {
            appendLine()
            appendLine("Unsupported (not counted): " + unsupported.joinToString { "${it.slug} — ${it.error}" })
        }
        appendLine()
        append("Cost: \$${totalCostUsd.setScale(4, RoundingMode.HALF_UP)}")
        appendLine(if (costIncomplete) "  (floor only — some calls ran on a model with no configured price)" else "")
        appendLine()
        if (passed) {
            appendLine("GATES PASS")
        } else {
            appendLine("GATES FAIL")
            failures.forEach { appendLine("  - $it") }
        }
    }

    private fun weighted(n: Int, d: Int): Double =
        if (d == 0) 100.0 else BigDecimal(n * 100.0 / d).setScale(2, RoundingMode.HALF_UP).toDouble()
}
