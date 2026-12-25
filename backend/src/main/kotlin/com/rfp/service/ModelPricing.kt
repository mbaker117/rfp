package com.rfp.service

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Per-million-token prices, so [com.rfp.domain.LlmCall] rows carry dollars and not just tokens. Prices move, so they
 * live in configuration (`rfp.llm.prices`), keyed by a prefix of the model id — `claude-sonnet-4` matches
 * `claude-sonnet-4-6`. A model with no configured price yields a null cost rather than a zero, because a call
 * counted as free is worse than a call counted as unknown.
 */
@Component
@ConfigurationProperties(prefix = "rfp.llm")
class ModelPricing {

    /**
     * model-id prefix -> "input/output" or "input/output/cached input" per million tokens. Without the third figure
     * cached input counts at the full rate: too much rather than too little.
     */
    var prices: Map<String, String> = emptyMap()

    /** @param cacheWrites only Anthropic charges for these, at 1.25 times the input rate (five-minute cache) */
    fun costUsd(model: String, inputTokens: Int, outputTokens: Int, cacheReads: Int = 0, cacheWrites: Int = 0, batch: Boolean = false): BigDecimal? {
        val price = prices.entries
            .filter { model.startsWith(it.key, ignoreCase = true) }
            .maxByOrNull { it.key.length }            // the most specific prefix wins
            ?.value ?: return null
        val rates = price.split("/").map { it.trim().toBigDecimalOrNull() ?: return null }
        if (rates.size !in 2..3) return null
        val (input, output) = rates
        val cached = rates.getOrElse(2) { input }
        val total = input * BigDecimal(inputTokens) + output * BigDecimal(outputTokens) + cached * BigDecimal(cacheReads) + input * CACHE_WRITE * BigDecimal(cacheWrites)
        return (if (batch) total * BATCH else total).divide(BigDecimal(1_000_000), 6, RoundingMode.HALF_UP)
    }

    private companion object {
        val CACHE_WRITE = BigDecimal("1.25")
        val BATCH = BigDecimal("0.5")
    }
}
