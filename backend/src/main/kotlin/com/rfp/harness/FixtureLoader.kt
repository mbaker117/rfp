package com.rfp.harness

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * Reads the fixture set from `/fixtures` (spec §9).
 *
 * Each fixture is a directory holding `fixture.json` (the document, declared) and `expected-lines.jsonl` (the
 * golden labels, one JSON object per line). JSONL rather than one array because labels are edited by hand and
 * reviewed in diffs: one line per label keeps a changed label to a one-line change.
 */
class FixtureLoader(private val root: Path = defaultRoot()) {

    private val mapper = JsonMapper.builder()
        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        // Unknown keys are fatal: a fixture is a test input, and a mistyped key that silently defaults makes the
        // fixture claim something its author did not write. A camelCase `imageOnly` did exactly that once — the
        // "scan" quietly kept its text layer and the OCR guard passed on a flag that had been dropped.
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()
        .registerKotlinModule()

    /** Every fixture, by slug order, so a report reads the same way every run. */
    fun load(): List<LoadedFixture> {
        require(root.isDirectory()) { "No fixture directory at ${root.toAbsolutePath()}" }
        return Files.list(root).use { stream ->
            stream.filter { it.isDirectory() && Files.exists(it.resolve("fixture.json")) }
                .sorted(compareBy { it.name })
                .toList()
        }.map { dir -> loadOne(dir) }
    }

    fun loadOne(dir: Path): LoadedFixture {
        val fixture = mapper.readValue<Fixture>(dir.resolve("fixture.json").toFile())
        require(fixture.slug == dir.name) {
            "Fixture in ${dir.name} declares slug '${fixture.slug}'; the directory name is the id, so they must match"
        }
        if (fixture.document.pages.any { it.imageOnly }) {
            require("ocr" in fixture.requires) {
                "Fixture ${fixture.slug} has an image-only page but does not declare requires: [\"ocr\"]; " +
                    "without that it would be scored as a failure instead of as unsupported"
            }
        }
        return LoadedFixture(fixture, goldenFor(dir), dir)
    }

    private fun goldenFor(dir: Path): List<GoldenLine> {
        val file = dir.resolve("expected-lines.jsonl")
        require(Files.exists(file)) { "Fixture ${dir.name} has no expected-lines.jsonl; a fixture without labels scores nothing" }
        return Files.readAllLines(file)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .map { mapper.readValue<GoldenLine>(it) }
    }

    companion object {
        /** `/fixtures` is at the repo root, as §9 names it; the backend's tests and CI both run from `backend/`. */
        fun defaultRoot(): Path = sequenceOf(Path.of("../fixtures"), Path.of("fixtures"))
            .firstOrNull { it.isDirectory() }
            ?: Path.of("../fixtures")
    }
}

data class LoadedFixture(
    val fixture: Fixture,
    val golden: List<GoldenLine>,
    val dir: Path,
) {
    val slug: String get() = fixture.slug

    /** Rows that should be extracted, as opposed to correctly skipped. */
    val expectedLines: List<GoldenLine> get() = golden.filter { it.skipReason == null }

    /** Rows that should be recognised and deliberately not extracted (§9 counts these toward line coverage). */
    val expectedSkips: List<GoldenLine> get() = golden.filter { it.skipReason != null }
}
