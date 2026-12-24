package com.rfp.service

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Per-million-token prices, so [LlmCall] rows carry dollars and not just tokens. Prices move, so they live in
 * configuration (`rfp.llm.prices`), keyed by a prefix of the model id — `claude-sonnet-4` matches
 * `claude-sonnet-4-6`. A model with no configured price yields a null cost rather than a zero, because a call
 * counted as free is worse than a call counted as unknown.
 */
@Component
@ConfigurationProperties(prefix = "rfp.llm")
class ModelPricing {

    /** model-id prefix -> "inputPerMillion/outputPerMillion", e.g. "claude-sonnet-4" to "3/15". */
    var prices: Map<String, String> = emptyMap()

    fun costUsd(model: String, inputTokens: Int, outputTokens: Int): BigDecimal? {
        val price = prices.entries
            .filter { model.startsWith(it.key, ignoreCase = true) }
            .maxByOrNull { it.key.length }            // the most specific prefix wins
            ?.value ?: return null
        val (inPer, outPer) = price.split("/").mapNotNull { it.trim().toBigDecimalOrNull() }
            .takeIf { it.size == 2 } ?: return null
        val million = BigDecimal(1_000_000)
        return (inPer * BigDecimal(inputTokens) + outPer * BigDecimal(outputTokens))
            .divide(million, 6, RoundingMode.HALF_UP)
    }
}
