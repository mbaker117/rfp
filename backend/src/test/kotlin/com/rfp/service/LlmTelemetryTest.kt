package com.rfp.service

import com.rfp.domain.LlmCall
import com.rfp.dto.AttributeUsage
import com.rfp.repository.LlmCallRepository
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Every call's tokens, cost and latency are recorded: no phase can be gated on numbers that are not captured. */
class LlmTelemetryTest {

    private val recorded = mutableListOf<LlmCall>()
    private val repo = mockk<LlmCallRepository>().also {
        every { it.save(any()) } answers { firstArg<LlmCall>().also { c -> recorded += c } }
    }
    private val pricing = ModelPricing().apply { prices = mapOf("deepseek-flash" to "0.30/1.20") }

    private class StubClient(
        val reply: String = """{"products":[]}""",
        val fail: Boolean = false
    ) : LlmClient {
        override fun modelId() = "deepseek-flash"
        override fun providerName() = "deepseek"
        override fun call(systemPrompt: String, userMessage: String) = callDetailed(systemPrompt, userMessage).text
        override fun callDetailed(systemPrompt: String, userMessage: String): LlmResponse {
            if (fail) throw LlmException("HTTP 429: rate limited")
            return LlmResponse(reply, truncated = false, inputTokens = 7_000, outputTokens = 15_000, cachedTokens = 200)
        }
    }

    @Test
    fun `a call records its task, model, tokens and cost in dollars`() {
        LlmService(StubClient(), null, repo, pricing).parseCatalogBatch("catalog text", emptyList())

        val call = recorded.single()
        assertThat(call.task).isEqualTo("parse_catalog_chunk")
        assertThat(call.model).isEqualTo("deepseek-flash")
        assertThat(call.provider).isEqualTo("deepseek")
        assertThat(call.promptVersion).isEqualTo(CATALOG_PROMPT_VERSION)
        assertThat(call.inputTokens).isEqualTo(7_000)
        assertThat(call.outputTokens).isEqualTo(15_000)
        assertThat(call.cachedTokens).isEqualTo(200)
        // 7,000 × $0.30/M + 15,000 × $1.20/M = $0.0021 + $0.018
        assertThat(call.costUsd).isEqualByComparingTo(BigDecimal("0.020100"))
        assertThat(call.failed).isFalse()
    }

    @Test
    fun `a failed call is recorded too, because it still cost tokens`() {
        val service = LlmService(StubClient(fail = true), null, repo, pricing)

        assertThatThrownBy { service.parseCatalogBatch("catalog text", emptyList()) }
            .isInstanceOf(LlmException::class.java)

        val call = recorded.single()
        assertThat(call.failed).isTrue()
        assertThat(call.errorMessage).contains("429")
        assertThat(call.task).isEqualTo("parse_catalog_chunk")
    }

    @Test
    fun `each task is recorded under its own name and tagged with the run`() {
        val service = LlmService(StubClient("""{"lines":[]}"""), null, repo, pricing)

        service.withTender(42L) { service.parseTenderLines("tender text", emptyList()) }

        assertThat(recorded.single().task).isEqualTo("parse_tender_lines")
        assertThat(recorded.single().tenderId).isEqualTo(42L)
    }

    @Test
    fun `a cache hit is not recorded as a call`() {
        val service = LlmService(StubClient("""{"groups":[]}"""), null, repo, pricing)
        val usage = listOf(AttributeUsage("phase", 5, listOf("1")))

        service.findDuplicateAttributes("AC Motor", usage)
        service.findDuplicateAttributes("AC Motor", usage)   // same prompt, served from cache

        assertThat(recorded).hasSize(1)
    }

    @Test
    fun `an unpriced model records no cost rather than a free one`() {
        val service = LlmService(StubClient(), null, repo, ModelPricing())   // no prices configured

        service.parseCatalogBatch("catalog text", emptyList())

        assertThat(recorded.single().costUsd).isNull()
        assertThat(recorded.single().inputTokens).isEqualTo(7_000)
    }

    @Test
    fun `the most specific price prefix wins`() {
        val prices = ModelPricing().apply { prices = mapOf("claude-sonnet" to "3/15", "claude-sonnet-5" to "2/10") }

        assertThat(prices.costUsd("claude-sonnet-5", 1_000_000, 0)).isEqualByComparingTo(BigDecimal("2"))
        assertThat(prices.costUsd("claude-sonnet-4-6", 1_000_000, 0)).isEqualByComparingTo(BigDecimal("3"))
    }
}
