package com.rfp.harness

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * P0's exit criterion: the harness runs end-to-end on a stub pipeline (§10).
 *
 * "End-to-end" means every stage is real — the fixtures are loaded from `/fixtures`, the documents are built
 * into actual .xlsx/.docx/.pdf bytes, a pipeline parses those bytes, the §9 metrics are computed from what it
 * produced, and the gates return a verdict CI can block on. Nothing here is stubbed except the pipeline itself.
 */
class HarnessTest {

    private val loader = FixtureLoader()

    // ------------------------------------------------------- fixtures (P0.3)

    @Test
    fun `the fixture set covers the nasties the spec names`() {
        val slugs = loader.load().map { it.slug }

        // §9's list, each one a different way a real tender breaks a reader.
        assertThat(slugs).contains(
            "merged-cells", "page-spanning-table", "dittos", "composites", "or-approved-equal",
            "rotated-scan", "arabic-indic-digits", "mixed-units", "stamps-watermarks", "injection-attempt",
        )
    }

    @Test
    fun `every fixture has labels, and every label is usable`() {
        loader.load().forEach { f ->
            assertThat(f.golden).describedAs("%s has labels", f.slug).isNotEmpty()
            f.golden.forEach { line ->
                assertThat(line.lineNo).describedAs("%s: every label has a line_no", f.slug).isNotBlank()
                if (line.skipReason == null) {
                    assertThat(line.description ?: line.className)
                        .describedAs("%s line %s: an extracted label says something", f.slug, line.lineNo)
                        .isNotNull()
                }
            }
        }
    }

    @Test
    fun `fixtures declare which rows should be skipped, so coverage can tell a skip from a loss`() {
        // §9 counts a source row as accounted for when extracted OR explicitly skipped. Without labelled skips,
        // dropping a real line and ignoring a heading would score the same.
        val withSkips = loader.load().filter { it.expectedSkips.isNotEmpty() }

        assertThat(withSkips.map { it.slug })
            .contains("merged-cells", "composites", "injection-attempt", "stamps-watermarks")
    }

    @Test
    fun `every declared document builds into a real file`() {
        loader.load().forEach { f ->
            val (bytes, ext) = FixtureDocuments.bytesFor(f.fixture)
            assertThat(bytes).describedAs("%s builds", f.slug).isNotEmpty()
            assertThat(ext).isIn("xlsx", "docx", "pdf")
        }
    }

    @Test
    fun `the scanned fixture really has no text layer, which is why it needs OCR`() {
        val scan = loader.load().single { it.slug == "rotated-scan" }
        val (bytes, ext) = FixtureDocuments.bytesFor(scan.fixture)

        val text = com.rfp.service.DocumentParsingService().extractText(bytes, ext)

        // Page 1 is a bitmap. If this ever starts returning the item numbers, the fixture has stopped being a
        // scan and the `requires: ["ocr"]` claim would be a lie.
        assertThat(text).doesNotContain("11.1", "Oxygen outlet")
        assertThat(scan.fixture.requires).contains("ocr")
    }

    // --------------------------------------------------- metric definitions (P0.5)

    @Test
    fun `line coverage counts a correctly skipped row as accounted for`() {
        val fixture = loader.load().single { it.slug == "merged-cells" }
        val everyLine = fixture.expectedLines.map { ExtractedLine(it.lineNo, it.description, it.qty, it.qtyUnit, it.attributes, it.className) }

        val withoutSkip = Metrics.score(fixture, PipelineOutput(everyLine))
        val withSkip = Metrics.score(fixture, PipelineOutput(everyLine, skipped = fixture.expectedSkips.map { it.lineNo }))

        assertThat(withoutSkip.lineCoveragePct).isLessThan(100.0)
        assertThat(withSkip.lineCoveragePct).isEqualTo(100.0)
    }

    @Test
    fun `a wrong but flagged line is not false-confident, an unflagged one is`() {
        val fixture = loader.load().single { it.slug == "merged-cells" }
        val wrongQty = fixture.expectedLines.map {
            ExtractedLine(it.lineNo, it.description, qty = 1.0, qtyUnit = it.qtyUnit, attributes = it.attributes, className = it.className)
        }

        val unflagged = Metrics.score(fixture, PipelineOutput(wrongQty))
        val flagged = Metrics.score(fixture, PipelineOutput(wrongQty.map { it.copy(requiresHumanReview = true) }))

        assertThat(unflagged.falseConfidentPct).isEqualTo(100.0)
        assertThat(flagged.falseConfidentPct).isEqualTo(0.0)
        // Flagging does not make a wrong answer right: field accuracy is unmoved.
        assertThat(flagged.fieldAccuracyPct).isEqualTo(unflagged.fieldAccuracyPct)
    }

    @Test
    fun `an Arabic-Indic line number matches its Latin label`() {
        assertThat(Metrics.normalizeLineNo("٥٫١")).isEqualTo("5.1")
        assertThat(Metrics.normalizeLineNo("5,1")).isEqualTo("5.1")
        assertThat(Metrics.normalizeLineNo(" 9.12 ")).isEqualTo("9.12")
    }

    @Test
    fun `a converted unit is not marked wrong over rounding, but a real difference is`() {
        assertThat(Metrics.valuesEqual(101.6, 101.6)).isTrue()
        assertThat(Metrics.valuesEqual(101.6, 101.59)).isTrue()      // 4 in, two decimals vs four
        assertThat(Metrics.valuesEqual(101.6, 100.0)).isFalse()      // 4 in is not 100 mm
        assertThat(Metrics.valuesEqual(63, "63")).isTrue()           // a number as text is the same number
        assertThat(Metrics.valuesEqual("IP54", "ip54")).isTrue()
        assertThat(Metrics.valuesEqual("IP54", "IP66")).isFalse()
    }

    @Test
    fun `a description is scored on the facts it carries, not on punctuation`() {
        assertThat(Metrics.descriptionMatches("MCCB, 4 pole, 63 A, 25 kA", "MCCB 4 pole 63 A 25 kA breaking")).isTrue()
        assertThat(Metrics.descriptionMatches("MCCB, 4 pole, 63 A", "MCCB, 4 pole, 100 A")).isFalse()
        assertThat(Metrics.descriptionMatches("MCCB, 4 pole", null)).isFalse()
    }

    @Test
    fun `a missed line and an invented line are both reported`() {
        val fixture = loader.load().single { it.slug == "dittos" }
        val output = PipelineOutput(listOf(ExtractedLine("1.1", "XLPE/SWA/PVC copper cable, 4 x 16 mm2"), ExtractedLine("9.9", "invented")))

        val score = Metrics.score(fixture, output)

        assertThat(score.missedLines).containsExactly("1.2", "1.3", "1.4", "1.5")
        assertThat(score.spuriousLines).containsExactly("9.9")
    }

    // ------------------------------------------------- end to end on the stub

    @Test
    fun `the harness runs end to end on the stub pipeline`() {
        val report = HarnessRunner().run(StubPipeline())

        assertThat(report.pipeline).isEqualTo("stub-regex-v1")
        assertThat(report.scores).hasSize(loader.load().size)

        // Every fixture reached a verdict: measured, unsupported, or errored with a reason. A fixture that
        // produced nothing at all would mean the harness silently skipped it.
        report.scores.forEach { s ->
            assertThat(s.unsupported || s.error != null || s.sourceRows > 0)
                .describedAs("%s reached a verdict", s.slug).isTrue()
        }

        // The scan is unsupported, not failed, and is excluded from the aggregates.
        assertThat(report.unsupported.map { it.slug }).containsExactly("rotated-scan")
        assertThat(report.scored).hasSize(report.scores.size - 1)

        // The stub is a real parser, so it must actually have read something out of the real documents.
        assertThat(report.scored.sumOf { it.foundLines }).isGreaterThan(0)

        println(report.render())
    }

    @Test
    fun `the gates fail on the stub, which is how we know they are wired`() {
        // The stub is a regex parser with no classifier: it cannot reach 99% coverage or the §9 headline target.
        // If this ever passes, either the stub became a real pipeline or a gate stopped being enforced.
        val report = HarnessRunner().run(StubPipeline())

        assertThat(report.passed).isFalse()
        assertThat(report.failures).isNotEmpty()
    }

    @Test
    fun `the gates pass when the pipeline is right, so a failure means something`() {
        val report = HarnessRunner().run(PerfectPipeline())

        assertThat(report.failures).isEmpty()
        assertThat(report.passed).isTrue()
        assertThat(report.lineCoveragePct).isEqualTo(100.0)
        assertThat(report.falseConfidentPct).isEqualTo(0.0)
    }

    @Test
    fun `a pipeline crash is reported as a result, not swallowed`() {
        val report = HarnessRunner().run(ExplodingPipeline())

        assertThat(report.errored).isNotEmpty()
        assertThat(report.errored.first().error).contains("IllegalStateException")
        assertThat(report.passed).isFalse()
        assertThat(report.failures).anySatisfy { assertThat(it).contains("errored") }
    }

    @Test
    fun `an unpriced run reports its cost as a floor rather than as the figure`() {
        val report = HarnessRunner().run(PerfectPipeline(costUsd = null))

        assertThat(report.costIncomplete).isTrue()
        assertThat(report.render()).contains("floor only")
    }

    @Test
    fun `a cost gate fires when one is set`() {
        val report = HarnessRunner().run(
            PerfectPipeline(costUsd = BigDecimal("0.50")),
            Gates(maxCostUsdPerFixture = BigDecimal("0.10")),
        )

        assertThat(report.passed).isFalse()
        assertThat(report.failures).anySatisfy { assertThat(it).contains("cost") }
    }

    @Test
    fun `the report is written where CI can pick it up`() {
        val runner = HarnessRunner()
        val report = runner.run(StubPipeline())

        val path = runner.writeJson(report)

        assertThat(path).exists()
        assertThat(java.nio.file.Files.readString(path)).contains("stub-regex-v1", "falseConfident", "slug")
    }

    @Test
    fun `a fixture whose slug does not match its directory is rejected`() {
        val dir = java.nio.file.Files.createTempDirectory("fixture-mismatch")
        java.nio.file.Files.writeString(
            dir.resolve("fixture.json"),
            """{"slug":"something-else","nasty":"x","document":{"kind":"xlsx","sheets":[]}}"""
        )
        java.nio.file.Files.writeString(dir.resolve("expected-lines.jsonl"), """{"line_no":"1"}""")

        assertThatThrownBy { FixtureLoader().loadOne(dir) }
            .hasMessageContaining("the directory name is the id")
    }

    /** Answers every fixture exactly, to prove a passing run is reachable and the gates are not simply always red. */
    private class PerfectPipeline(private val costUsd: BigDecimal? = BigDecimal("0.01")) : HarnessPipeline {
        override val name = "perfect"
        override val capabilities = setOf("ocr", "text-layer")
        override fun run(fixture: Fixture, document: ByteArray, format: String): PipelineOutput {
            val loaded = FixtureLoader().load().single { it.slug == fixture.slug }
            return PipelineOutput(
                lines = loaded.expectedLines.map {
                    ExtractedLine(
                        lineNo = it.lineNo, description = it.description, qty = it.qty, qtyUnit = it.qtyUnit,
                        attributes = it.attributes, className = it.className, equalAllowed = it.equalAllowed,
                        inheritFrom = it.inheritFrom, composite = it.composite,
                        requiresHumanReview = it.requiresHumanReview,
                    )
                },
                skipped = loaded.expectedSkips.map { it.lineNo },
                costUsd = costUsd,
            )
        }
    }

    private class ExplodingPipeline : HarnessPipeline {
        override val name = "exploding"
        override val capabilities = setOf("ocr", "text-layer")
        override fun run(fixture: Fixture, document: ByteArray, format: String): PipelineOutput =
            throw IllegalStateException("parser blew up on ${fixture.slug}")
    }
}
