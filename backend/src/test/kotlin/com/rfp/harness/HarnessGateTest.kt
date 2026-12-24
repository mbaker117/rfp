package com.rfp.harness

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * The regression gate (§9: *CI: harness runs on every PR touching prompts, models, retrieval, or pipeline code;
 * regression gates block merge*).
 *
 * It lives in the ordinary test suite on purpose. The spec asks for the harness on *PRs that touch* certain
 * paths; running it on every build is stricter and simpler, costs a few seconds because the stub makes no model
 * call, and means a local `mvn test` catches a regression before it reaches a PR at all. A path filter can only
 * ever be wrong in the direction of missing something.
 *
 * Set `HARNESS_REBASELINE=true` to write the current numbers back. That is a deliberate act with a diff to
 * review — the point of a baseline is that lowering it is visible.
 */
class HarnessGateTest {

    @Test
    fun `the harness does not regress against the committed baseline`() {
        val runner = HarnessRunner()
        val report = runner.run(StubPipeline())
        runner.writeJson(report)                 // CI uploads this as the run's artifact

        val path = Baseline.defaultPath()

        if (System.getenv("HARNESS_REBASELINE") == "true") {
            Baseline.write(Baseline.from(report, "Re-baselined from a run of ${report.pipeline}."), path)
            println("Baseline rewritten at ${path.toAbsolutePath()}; review the diff before committing.")
            return
        }

        assertThat(Files.exists(path))
            .describedAs("A baseline must exist at %s, else nothing blocks a regression", path.toAbsolutePath())
            .isTrue()

        val regressions = RegressionCheck().compare(report, Baseline.read(path))

        assertThat(regressions)
            .describedAs(
                "Harness regressed against %s.\n%s\nIf the change is intended, re-run with " +
                    "HARNESS_REBASELINE=true and commit the new baseline.",
                path, report.render()
            )
            .isEmpty()
    }

    @Test
    fun `the baseline describes the pipeline that is actually run`() {
        val baseline = Baseline.read(Baseline.defaultPath())

        // A baseline left behind from another pipeline would pass every comparison vacuously.
        assertThat(baseline.pipeline).isEqualTo(StubPipeline().name)
        assertThat(baseline.note).isNotBlank()
        assertThat(baseline.fixtures).isNotEmpty()
    }

    @Test
    fun `a drop in any single fixture fails, even when the totals improve`() {
        val report = HarnessRunner().run(StubPipeline())
        val baseline = Baseline.from(report, "test")

        // One fixture made worse, the headline totals made better: the per-fixture check is what catches this.
        val tampered = baseline.copy(
            lineCoveragePct = 0.0,
            fieldAccuracyPct = 0.0,
            falseConfidentPct = 100.0,
            fixtures = baseline.fixtures.mapValues { (_, f) -> f.copy(lineCoveragePct = f.lineCoveragePct + 10) },
        )

        val regressions = RegressionCheck().compare(report, tampered)

        assertThat(regressions).isNotEmpty()
        assertThat(regressions).anySatisfy { assertThat(it).contains("line coverage") }
    }

    @Test
    fun `a rise in the false-confident rate fails, because it may never increase`() {
        val report = HarnessRunner().run(StubPipeline())
        val stricter = Baseline.from(report, "test").let {
            it.copy(falseConfidentPct = it.falseConfidentPct - 1.0)
        }

        val regressions = RegressionCheck().compare(report, stricter)

        assertThat(regressions).anySatisfy { assertThat(it).contains("must not increase, ever") }
    }

    @Test
    fun `a fixture that stops being scored fails rather than quietly leaving the report`() {
        val report = HarnessRunner().run(StubPipeline())
        val baseline = Baseline.from(report, "test").let {
            it.copy(fixtures = it.fixtures + ("deleted-fixture" to FixtureBaseline(100.0, 100.0, 0.0, 5)))
        }

        val regressions = RegressionCheck().compare(report, baseline)

        assertThat(regressions).anySatisfy { assertThat(it).contains("deleted-fixture") }
    }

    @Test
    fun `comparing a different pipeline against this baseline fails instead of passing vacuously`() {
        val report = HarnessRunner().run(StubPipeline())
        val otherBaseline = Baseline.from(report, "test").copy(pipeline = "some-other-pipeline")

        val regressions = RegressionCheck().compare(report, otherBaseline)

        assertThat(regressions).anySatisfy { assertThat(it).contains("baseline is for pipeline") }
    }

    @Test
    fun `an unchanged run passes`() {
        val report = HarnessRunner().run(StubPipeline())

        assertThat(RegressionCheck().compare(report, Baseline.from(report, "test"))).isEmpty()
    }
}
