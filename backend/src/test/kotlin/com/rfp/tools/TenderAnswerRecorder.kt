package com.rfp.tools

import com.rfp.harness.FixtureDocuments
import com.rfp.harness.FixtureLoader
import com.rfp.harness.RecordedAnswers
import com.rfp.harness.ReplayPipeline
import com.rfp.service.tender.PageTranscriber
import org.apache.pdfbox.Loader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

/**
 * Re-records the model answers the harness replays. Runs only with RFP_TENDER_RECORD_DIR set.
 *
 * Each run writes every prompt that has no answer yet to `<dir>/<slug>-<key>.prompt.txt`. Have a model answer it into
 * `<dir>/<slug>-<key>.answer.json` and run again: a second pass asks only about rows the first left out, so there may
 * be a second round. When nothing is missing the answers are written to `fixtures/<slug>/recorded.json`.
 * RFP_TENDER_RECORD_MODEL names the model that answered.
 */
@EnabledIfEnvironmentVariable(named = "RFP_TENDER_RECORD_DIR", matches = ".+")
class TenderAnswerRecorder {

    private class Waiting : RuntimeException()

    @Test
    fun record() {
        val dir = Path.of(System.getenv("RFP_TENDER_RECORD_DIR")).also(Files::createDirectories)
        val model = System.getenv("RFP_TENDER_RECORD_MODEL") ?: "unknown"
        FixtureLoader().load().filter { (it.fixture.requires - ReplayPipeline().capabilities).isEmpty() }.forEach { loaded ->
            val used = linkedMapOf<String, String>()
            val pipeline = ReplayPipeline { slug, system, user ->
                val key = RecordedAnswers.key(system, user)
                val answer = dir.resolve("$slug-$key.answer.json")
                if (!Files.exists(answer)) {
                    Files.writeString(dir.resolve("$slug-$key.prompt.txt"), "$system\n\n$user")
                    Regex("""\[page (\d+) (\w+)]""").find(user)?.let { match ->
                        Loader.loadPDF(FixtureDocuments.bytesFor(loaded.fixture).first).use { pdf ->
                            Files.write(dir.resolve("$slug-$key.png"), PageTranscriber.render(pdf, match.groupValues[1].toInt(), PageTranscriber.Part.valueOf(match.groupValues[2])).bytes)
                        }
                    }
                    throw Waiting()
                }
                Files.readString(answer).trim().also { used[key] = it }
            }
            val (bytes, ext) = FixtureDocuments.bytesFor(loaded.fixture)
            try {
                pipeline.extract(loaded.fixture, bytes, ext)
                RecordedAnswers.write(loaded.slug, RecordedAnswers(model, LocalDate.now().toString(), used))
                println("${loaded.slug}: recorded ${used.size} answer(s)")
            } catch (_: Waiting) {
                println("${loaded.slug}: waiting for an answer")
            }
        }
    }
}
