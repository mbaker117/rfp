package com.rfp.service.catalog.decoder

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * Reads decoder packs from `/decoders` (spec §4.1 T2).
 *
 * Each pack is a directory holding `pack.json` (the token grammar) and `cases.jsonl` (the ≥30 cases that license
 * it to run). Same shape as `/fixtures` and for the same reason: a grammar and its examples belong side by side,
 * reviewable as text by someone who knows the product rather than the code.
 */
class DecoderPackLoader(private val root: Path = defaultRoot()) {

    private val log = LoggerFactory.getLogger(javaClass)

    private val mapper = JsonMapper.builder()
        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        // Unknown keys are fatal, as in the fixture loader: a mistyped key that silently defaults makes a pack
        // claim something its author did not write, and a decoder's values outrank every parse.
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()
        .registerKotlinModule()

    fun load(): List<LoadedPack> {
        if (!root.isDirectory()) {
            log.info("No decoder directory at {}; T2 decoding is unavailable", root.toAbsolutePath())
            return emptyList()
        }
        return Files.list(root).use { stream ->
            stream.filter { it.isDirectory() && Files.exists(it.resolve("pack.json")) }
                .sorted(compareBy { it.name })
                .toList()
        }.map { loadOne(it) }
    }

    fun loadOne(dir: Path): LoadedPack {
        val pack = mapper.readValue<DecoderPack>(dir.resolve("pack.json").toFile())
        val casesFile = dir.resolve("cases.jsonl")
        require(Files.exists(casesFile)) {
            "Decoder pack ${dir.name} has no cases.jsonl; §4.2 A3 does not allow an untested pack to deploy"
        }
        val cases = Files.readAllLines(casesFile)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .map { mapper.readValue<DecoderCase>(it) }
        return LoadedPack(pack, cases)
    }

    companion object {
        /** `/decoders` at the repo root; the backend's tests and CI both run from `backend/`. */
        fun defaultRoot(): Path = sequenceOf(Path.of("../decoders"), Path.of("decoders"))
            .firstOrNull { it.isDirectory() }
            ?: Path.of("../decoders")
    }
}

/**
 * Builds the engine from the packs on disk at startup.
 *
 * A pack that fails its suite is dropped by [DecoderEngine] with an error in the log rather than taking the
 * application down: one broken grammar should cost its own principal's decoding, not every principal's.
 */
@Configuration
class DecoderConfig {

    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun decoderEngine(): DecoderEngine {
        val packs = runCatching { DecoderPackLoader().load() }
            .onFailure { log.error("Could not read decoder packs; T2 decoding is unavailable", it) }
            .getOrDefault(emptyList())
        val engine = DecoderEngine(packs)
        log.info("Decoder packs loaded: {}", engine.loadedPackIds.ifEmpty { listOf("none") })
        if (engine.rejectedPackIds.isNotEmpty()) {
            log.error("Decoder packs REJECTED for failing their own suite: {}", engine.rejectedPackIds)
        }
        return engine
    }
}
