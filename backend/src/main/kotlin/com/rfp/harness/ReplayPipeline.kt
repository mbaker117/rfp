package com.rfp.harness

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.rfp.service.LlmResponse
import com.rfp.service.tender.KnownClass
import com.rfp.service.tender.PageScan
import com.rfp.service.tender.PageTranscriber
import com.rfp.service.tender.ScanReader
import com.rfp.service.tender.TenderExtraction
import com.rfp.service.tender.TenderInterpreter
import com.rfp.service.tender.TenderStructureParser
import com.rfp.service.tender.WindowReader
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** A model's answers to the prompts one fixture produces, keyed by a hash of the exact prompt. */
data class RecordedAnswers(val model: String, val recordedOn: String, val answers: Map<String, String>) {
    companion object {
        private val mapper = JsonMapper.builder().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(SerializationFeature.INDENT_OUTPUT).build().registerKotlinModule()

        fun path(slug: String): Path = FixtureLoader.defaultRoot().resolve(slug).resolve("recorded.json")
        fun read(slug: String): RecordedAnswers? = path(slug).takeIf { Files.exists(it) }?.let { mapper.readValue<RecordedAnswers>(it.toFile()) }
        fun write(slug: String, answers: RecordedAnswers) { Files.writeString(path(slug), mapper.writeValueAsString(answers) + "\n") }

        fun key(system: String, user: String): String = MessageDigest.getInstance("SHA-256")
            .digest("$system\n----\n$user".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
    }
}

class MissingRecording(slug: String, val key: String) : RuntimeException(
    "No recorded answer for $slug ($key). The prompt or the rows changed, so the old answer no longer applies; " +
        "re-record it with TenderAnswerRecorder (see fixtures/README.md)."
)

/**
 * The production tender pipeline, with a model's recorded answers in place of the call. Parsing, row reconciliation
 * and every validator run for real; only the network is missing, so it is free, repeatable and can gate a build.
 *
 * What it cannot show is how a different model, or the same one on another day, would answer.
 */
class ReplayPipeline(
    private val answer: (slug: String, system: String, user: String) -> String = ::recorded,
) : HarnessPipeline {

    override val name = "tender-extraction-replay"
    override val capabilities = setOf("text-layer", "ocr")

    override fun run(fixture: Fixture, document: ByteArray, format: String): PipelineOutput {
        val started = System.currentTimeMillis()
        val extraction = extract(fixture, document, format)
        return PipelineOutput(
            lines = extraction.lines.map { line ->
                val brand = line.brands.singleOrNull()?.brand
                ExtractedLine(
                    lineNo = line.lineNo,
                    description = line.description,
                    qty = line.qty?.value?.toDouble(),
                    qtyUnit = line.qty?.unit,
                    // The labels list a brand among the attributes; the contract keeps it in brand_mentions.
                    attributes = line.canonical + (brand?.let { mapOf("brand" to it) } ?: emptyMap()),
                    className = line.className,
                    equalAllowed = line.brands.firstOrNull()?.equalAllowed,
                    inheritFrom = line.inheritFrom,
                    composite = line.composite,
                    requiresHumanReview = line.needsReview,
                )
            },
            skippedRows = extraction.skipped.map { it.row.rawText },
            costUsd = BigDecimal.ZERO,
            wallClockMs = System.currentTimeMillis() - started,
        )
    }

    fun extract(fixture: Fixture, document: ByteArray, format: String): TenderExtraction {
        // Keyed by page and not by picture: the picture is drawn with whatever font the machine has.
        val scans = ScanReader { _, page ->
            fun look(part: PageTranscriber.Part) =
                PageTranscriber.parse(answer(fixture.slug, PageTranscriber.SYSTEM, "${part.prompt} [page $page ${part.name}]"))
            val cells = checkNotNull(look(PageTranscriber.Part.WHOLE)) { "unusable transcription" }
            PageScan.Read(PageTranscriber.confirm(PageTranscriber.gridRows(cells, page), ::look))
        }
        val structure = TenderStructureParser().parse(document, format, scans)
        val reader = WindowReader { system, user -> LlmResponse(answer(fixture.slug, system, user), truncated = false) }
        return TenderInterpreter(classes()).interpret(structure, reader)
    }

    companion object {
        /** The product classes the harness's catalog has: frozen, and including some no fixture asks for. */
        fun classes(): List<KnownClass> = JsonMapper.builder().build().registerKotlinModule()
            .readValue(FixtureLoader.defaultRoot().resolve("classes.json").toFile())

        private fun recorded(slug: String, system: String, user: String): String {
            val key = RecordedAnswers.key(system, user)
            return RecordedAnswers.read(slug)?.answers?.get(key) ?: throw MissingRecording(slug, key)
        }
    }
}
