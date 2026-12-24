package com.rfp.harness

import com.rfp.service.tender.TenderPrompt
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * The regression gate on the production extraction pipeline (§8.2: *any prompt/model change must pass golden tests
 * to ship*). The model's answers are recorded, so it costs nothing; `HARNESS_REBASELINE=true` rewrites the baseline.
 */
class ExtractionGateTest {

    private val report by lazy { HarnessRunner(workDir = java.nio.file.Path.of("target", "harness-extraction")).run(ReplayPipeline()) }

    @Test
    fun `extraction does not regress against the committed baseline`() {
        println(report.render())
        report.scored.forEach { s -> s.fieldMisses.forEach { println("  ${s.slug} ${it.lineNo} ${it.field}: want ${it.expected}, got ${it.actual}") } }

        val path = Baseline.extractionPath()
        if (System.getenv("HARNESS_REBASELINE") == "true") {
            val models = report.scored.mapNotNull { RecordedAnswers.read(it.slug)?.model }.distinct().joinToString()
            Baseline.write(Baseline.from(report, "The production pipeline replaying recorded answers from $models. Synthetic fixtures only: not evidence about real tenders."), path)
            return
        }
        assertThat(RegressionCheck().compare(report, Baseline.read(path))).describedAs(report.render()).isEmpty()
    }

    @Test
    fun `every source row of every fixture is accounted for`() {
        assertThat(report.errored).isEmpty()
        assertThat(report.lineCoveragePct).isGreaterThanOrEqualTo(99.0)
        assertThat(report.scored.flatMap { it.spuriousLines }).isEmpty()
    }

    @Test
    fun `a changed prompt cannot be judged by an answer to the old one`() {
        val pipeline = ReplayPipeline { slug, system, user ->
            val key = RecordedAnswers.key("$system changed", user)
            RecordedAnswers.read(slug)?.answers?.get(key) ?: throw MissingRecording(slug, key)
        }
        val fixture = FixtureLoader().load().first()
        val (bytes, ext) = FixtureDocuments.bytesFor(fixture.fixture)
        assertThatThrownBy { pipeline.run(fixture.fixture, bytes, ext) }.isInstanceOf(MissingRecording::class.java)
    }

    @Test
    fun `no fixture's prompt contains a price`() {
        assertThat(TenderPrompt.system(ReplayPipeline.classes())).doesNotContainIgnoringCase("unit price")
    }
}
