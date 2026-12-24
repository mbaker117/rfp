package com.rfp.harness

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.nio.file.Files
import java.nio.file.Path

/**
 * The committed numbers a run is compared against (§9: *regression gates block merge*; the false-confident rate
 * **must not increase, ever**).
 *
 * Absolute gates cannot be the whole story yet. The spec's targets — 99% line coverage, ≤2% false-confident —
 * describe a finished pipeline, and the stub is a regex parser that cannot reach them; gating on absolutes today
 * would mean a permanently red build, which teaches a team to ignore the build. A baseline gate works from the
 * first commit: whatever the numbers are, they may not get worse.
 *
 * So both exist. [Gates] holds the spec's targets and is reported; the baseline is what blocks a merge.
 */
data class Baseline(
    val pipeline: String,
    /** Why these numbers are what they are — read by whoever is about to change them. */
    val note: String = "",
    val lineCoveragePct: Double,
    val fieldAccuracyPct: Double,
    val falseConfidentPct: Double,
    /** Per fixture, so an improvement in one cannot hide a regression in another. */
    val fixtures: Map<String, FixtureBaseline> = emptyMap(),
) {
    companion object {
        private val mapper = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build()
            .registerKotlinModule()

        fun read(path: Path): Baseline = mapper.readValue(path.toFile())

        fun write(baseline: Baseline, path: Path) {
            Files.createDirectories(path.parent)
            Files.writeString(path, mapper.writeValueAsString(baseline))
        }

        /** Derives a baseline from a run, for the first commit and for a deliberate re-baseline. */
        fun from(report: HarnessReport, note: String): Baseline = Baseline(
            pipeline = report.pipeline,
            note = note,
            lineCoveragePct = report.lineCoveragePct,
            fieldAccuracyPct = report.fieldAccuracyPct,
            falseConfidentPct = report.falseConfidentPct,
            fixtures = report.scored.associate {
                it.slug to FixtureBaseline(it.lineCoveragePct, it.fieldAccuracyPct, it.falseConfidentPct, it.foundLines)
            },
        )

        /** The numbers of the real pipeline, replayed; see [ReplayPipeline]. */
        fun extractionPath(): Path = defaultPath().resolveSibling("baseline-extraction.json")

        /** `/fixtures/baseline.json`, beside the fixtures it describes. */
        fun defaultPath(): Path = sequenceOf(Path.of("../fixtures"), Path.of("fixtures"))
            .firstOrNull { Files.isDirectory(it) }
            ?.resolve("baseline.json")
            ?: Path.of("../fixtures/baseline.json")
    }
}

data class FixtureBaseline(
    val lineCoveragePct: Double,
    val fieldAccuracyPct: Double,
    val falseConfidentPct: Double,
    val foundLines: Int,
)

/**
 * Compares a run against the committed baseline.
 *
 * [tolerance] absorbs arithmetic jitter only — the metrics are deterministic for a deterministic pipeline, so
 * anything beyond rounding is a real change. It is not a slack allowance: a drop worth 0.5 points is a drop.
 */
class RegressionCheck(private val tolerance: Double = 0.01) {

    fun compare(report: HarnessReport, baseline: Baseline): List<String> = buildList {
        if (report.pipeline != baseline.pipeline) {
            // Comparing a different pipeline's numbers to these would be meaningless, and silently passing is
            // worse than failing: it would retire the gate without anyone deciding to.
            add("baseline is for pipeline '${baseline.pipeline}' but this run is '${report.pipeline}'")
            return@buildList
        }

        worse("line coverage", report.lineCoveragePct, baseline.lineCoveragePct, higherIsBetter = true)?.let(::add)
        worse("field accuracy", report.fieldAccuracyPct, baseline.fieldAccuracyPct, higherIsBetter = true)?.let(::add)
        // §9's headline, and the one gate the spec states as absolute: it must not increase, ever.
        worse("false-confident rate", report.falseConfidentPct, baseline.falseConfidentPct, higherIsBetter = false)
            ?.let { add("$it  (§9: must not increase, ever)") }

        val scored = report.scored.associateBy { it.slug }
        baseline.fixtures.forEach { (slug, want) ->
            val got = scored[slug]
            if (got == null) {
                // A fixture that stops being measured is a silent loss of coverage, so it fails rather than
                // disappearing from the report.
                add("fixture '$slug' is in the baseline but was not scored in this run")
                return@forEach
            }
            worse("$slug line coverage", got.lineCoveragePct, want.lineCoveragePct, true)?.let(::add)
            worse("$slug field accuracy", got.fieldAccuracyPct, want.fieldAccuracyPct, true)?.let(::add)
            worse("$slug false-confident", got.falseConfidentPct, want.falseConfidentPct, false)?.let(::add)
            if (got.foundLines < want.foundLines) {
                add("$slug found ${got.foundLines} lines, baseline ${want.foundLines}")
            }
        }
    }

    private fun worse(label: String, actual: Double, baseline: Double, higherIsBetter: Boolean): String? {
        val regressed = if (higherIsBetter) actual < baseline - tolerance else actual > baseline + tolerance
        return if (regressed) "$label: $actual vs baseline $baseline" else null
    }
}
