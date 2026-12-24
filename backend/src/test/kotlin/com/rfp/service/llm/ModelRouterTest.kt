package com.rfp.service.llm

import com.rfp.domain.LlmCall
import com.rfp.repository.LlmCallRepository
import com.rfp.service.LlmClient
import com.rfp.service.LlmException
import com.rfp.service.LlmResponse
import com.rfp.service.ModelPricing
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.math.BigDecimal

/**
 * The router owns the rules a prompt cannot enforce: which model answers, how many attempts it gets, what
 * answers instead, what each attempt cost, and when the run has spent its budget (spec §8, §5.3, rule 7).
 */
class ModelRouterTest {

    private val recorded = mutableListOf<LlmCall>()
    private val repo = mockk<LlmCallRepository>().also {
        every { it.save(any()) } answers { firstArg<LlmCall>().also { c -> recorded += c } }
    }
    private val slept = mutableListOf<Long>()

    /** Answers, or fails, on a script: one entry per attempt. */
    private class ScriptedClient(
        private val script: List<Result<LlmResponse>>,
        private val model: String = "model-a",
        private val provider: String = "testing",
    ) : LlmClient {
        var calls = 0
        override fun modelId() = model
        override fun providerName() = provider
        override fun call(systemPrompt: String, userMessage: String) = callDetailed(systemPrompt, userMessage).text
        override fun callDetailed(systemPrompt: String, userMessage: String): LlmResponse {
            val step = script.getOrElse(calls) { script.last() }
            calls++
            return step.getOrThrow()
        }
    }

    private fun ok(text: String = """{"ok":true}""") =
        Result.success(LlmResponse(text, truncated = false, inputTokens = 1_000, outputTokens = 2_000))

    private fun fails(e: Exception) = Result.failure<LlmResponse>(e)

    private fun router(
        routes: Map<String, String> = emptyMap(),
        factory: LlmClientFactory? = null,
        guard: BudgetGuard? = null,
        maxAttempts: Int = 2,
    ) = ModelRouter(
        factory = factory,
        modelRoutes = ModelRoutes().apply { this.routes = routes },
        budgetGuard = guard,
        llmCallRepo = repo,
        pricing = ModelPricing().apply { prices = mapOf("model-a" to "1/2") },
        maxAttempts = maxAttempts,
        retryBaseDelayMs = 10,
    ).also { it.sleeper = { ms -> slept += ms } }

    // ---------------------------------------------------------------- routing

    @Test
    fun `a task with no route runs on the configured client`() {
        val client = ScriptedClient(listOf(ok()))

        val response = router().call("parse_catalog_chunk", client, "sys", "user")

        assertThat(response.text).isEqualTo("""{"ok":true}""")
        assertThat(client.calls).isEqualTo(1)
        assertThat(recorded.single().model).isEqualTo("model-a")
    }

    @Test
    fun `a route sends the task to its own model instead of the configured one`() {
        val routed = ScriptedClient(listOf(ok("""{"routed":true}""")), model = "deepseek-flash")
        val factory = mockk<LlmClientFactory>()
        every { factory.hasKeyFor(any()) } returns true
        every { factory.clientFor(ModelTarget("deepseek", "deepseek-flash")) } returns routed
        val configured = ScriptedClient(listOf(ok()))

        val response = router(
            routes = mapOf("parse_catalog_chunk" to "deepseek:deepseek-flash"),
            factory = factory,
        ).call("parse_catalog_chunk", configured, "sys", "user")

        assertThat(response.text).isEqualTo("""{"routed":true}""")
        assertThat(configured.calls).isZero()
    }

    @Test
    fun `a route whose provider has no key is skipped, and the task still runs`() {
        val factory = mockk<LlmClientFactory>()
        every { factory.hasKeyFor(any()) } returns false
        val configured = ScriptedClient(listOf(ok()))

        router(routes = mapOf("parse_catalog_chunk" to "openai:gpt-5-mini"), factory = factory)
            .call("parse_catalog_chunk", configured, "sys", "user")

        assertThat(configured.calls).isEqualTo(1)
    }

    @Test
    fun `route keys are matched however they were written in yaml`() {
        val routes = ModelRoutes().apply { routes = mapOf("Parse-Catalog.Chunk" to "deepseek:deepseek-flash") }

        assertThat(routes.routeFor("parse_catalog_chunk")?.primary)
            .isEqualTo(ModelTarget("deepseek", "deepseek-flash"))
    }

    @Test
    fun `a malformed route is dropped without taking the other tasks down`() {
        val routes = ModelRoutes().apply {
            routes = mapOf(
                "parse_catalog_chunk" to "nosuchprovider:whatever",
                "parse_tender_lines" to "deepseek:deepseek-flash",
            )
        }

        assertThat(routes.routeFor("parse_catalog_chunk")).isNull()
        assertThat(routes.routeFor("parse_tender_lines")).isNotNull()
    }

    // ------------------------------------------------------------- attempts

    @Test
    fun `a transport error is retried, with backoff, up to the attempt cap`() {
        val client = ScriptedClient(listOf(fails(IOException("connection reset")), ok()))

        val response = router().call("parse_tender_lines", client, "sys", "user")

        assertThat(response.text).isEqualTo("""{"ok":true}""")
        assertThat(client.calls).isEqualTo(2)
        assertThat(slept).hasSize(1)
        // Both attempts are recorded: the failed one still cost tokens, and a retry rate must be visible.
        assertThat(recorded).hasSize(2)
        assertThat(recorded.first().failed).isTrue()
        assertThat(recorded.last().failed).isFalse()
    }

    @Test
    fun `attempts stop at the cap rather than looping`() {
        val client = ScriptedClient(listOf(fails(LlmException("LLM API error 429: rate limited"))))

        assertThatThrownBy { router().call("parse_tender_lines", client, "sys", "user") }
            .isInstanceOf(LlmException::class.java)

        assertThat(client.calls).isEqualTo(2)        // rule 7: two attempts per stage, never a retry loop
    }

    @Test
    fun `a rejected key is fatal at once, not retried`() {
        val client = ScriptedClient(listOf(fails(LlmException("LLM API error 401: invalid x-api-key"))))

        assertThatThrownBy { router().call("parse_tender_lines", client, "sys", "user") }
            .hasMessageContaining("401")

        assertThat(client.calls).isEqualTo(1)
        assertThat(slept).isEmpty()
    }

    @Test
    fun `server errors and rate limits are retryable, client errors are not`() {
        val r = router()
        assertThat(r.retryable(IOException("timeout"))).isTrue()
        assertThat(r.retryable(LlmException("LLM API error 429: slow down"))).isTrue()
        assertThat(r.retryable(LlmException("LLM API error 503: overloaded"))).isTrue()
        assertThat(r.retryable(LlmException("LLM API error 400: bad request"))).isFalse()
        assertThat(r.retryable(LlmException("LLM API error 403: forbidden"))).isFalse()
        assertThat(r.retryable(LlmException("LLM API error 404: unknown model"))).isFalse()
    }

    // ------------------------------------------------------------- fallback

    @Test
    fun `a model that cannot answer hands to the fallback, then to the escalation`() {
        val primary = ScriptedClient(listOf(fails(LlmException("LLM API error 429: rate limited"))), model = "cheap")
        val fallback = ScriptedClient(listOf(fails(LlmException("LLM API error 500: boom"))), model = "mid")
        val escalation = ScriptedClient(listOf(ok("""{"escalated":true}""")), model = "strong")
        val factory = mockk<LlmClientFactory>()
        every { factory.hasKeyFor(any()) } returns true
        every { factory.clientFor(ModelTarget("deepseek", "cheap")) } returns primary
        every { factory.clientFor(ModelTarget("openai", "mid")) } returns fallback
        every { factory.clientFor(ModelTarget("anthropic", "strong")) } returns escalation

        val response = router(
            routes = mapOf("parse_tender_lines" to "deepseek:cheap | openai:mid | anthropic:strong"),
            factory = factory,
        ).call("parse_tender_lines", primary, "sys", "user")

        assertThat(response.text).isEqualTo("""{"escalated":true}""")
        assertThat(recorded.map { it.model }).containsExactly("cheap", "cheap", "mid", "mid", "strong")
    }

    @Test
    fun `a fatal refusal on one provider still lets a different provider answer`() {
        val primary = ScriptedClient(listOf(fails(LlmException("LLM API error 401: bad key"))), model = "cheap")
        val fallback = ScriptedClient(listOf(ok("""{"second":true}""")), model = "mid")
        val factory = mockk<LlmClientFactory>()
        every { factory.hasKeyFor(any()) } returns true
        every { factory.clientFor(ModelTarget("deepseek", "cheap")) } returns primary
        every { factory.clientFor(ModelTarget("openai", "mid")) } returns fallback

        val response = router(
            routes = mapOf("parse_tender_lines" to "deepseek:cheap | openai:mid"),
            factory = factory,
        ).call("parse_tender_lines", primary, "sys", "user")

        assertThat(response.text).isEqualTo("""{"second":true}""")
        assertThat(primary.calls).isEqualTo(1)      // not retried on its own ladder rung
    }

    // --------------------------------------------------------------- budget

    @Test
    fun `the budget is checked before the call, not after it`() {
        every { repo.totalCostForTender(7L) } returns BigDecimal("3.00")
        every { repo.countUnpricedForTender(7L) } returns 0L
        val client = ScriptedClient(listOf(ok()))

        assertThatThrownBy {
            router(guard = BudgetGuard(repo)).call(
                task = "parse_tender_lines",
                default = client,
                systemPrompt = "sys",
                userMessage = "user",
                budget = RunBudget.Tender(7L, BigDecimal("3.00")),
                tenderId = 7L,
            )
        }.isInstanceOf(BudgetExceededException::class.java)

        assertThat(client.calls).isZero()           // the exhausted run buys nothing more
    }

    @Test
    fun `an exhausted budget is not retried and does not fall back to another model`() {
        every { repo.totalCostForTender(7L) } returns BigDecimal("5.00")
        every { repo.countUnpricedForTender(7L) } returns 0L
        val factory = mockk<LlmClientFactory>()
        every { factory.hasKeyFor(any()) } returns true
        every { factory.clientFor(any()) } returns ScriptedClient(listOf(ok()))

        assertThatThrownBy {
            router(
                routes = mapOf("parse_tender_lines" to "deepseek:cheap | openai:mid"),
                factory = factory,
                guard = BudgetGuard(repo),
            ).call(
                task = "parse_tender_lines",
                default = ScriptedClient(listOf(ok())),
                systemPrompt = "sys",
                userMessage = "user",
                budget = RunBudget.Tender(7L, BigDecimal("3.00")),
            )
        }.isInstanceOf(BudgetExceededException::class.java)

        assertThat(recorded).isEmpty()
        assertThat(slept).isEmpty()
    }

    @Test
    fun `a run under budget proceeds`() {
        every { repo.totalCostForTender(7L) } returns BigDecimal("0.40")
        every { repo.countUnpricedForTender(7L) } returns 0L
        val client = ScriptedClient(listOf(ok()))

        router(guard = BudgetGuard(repo)).call(
            task = "parse_tender_lines",
            default = client,
            systemPrompt = "sys",
            userMessage = "user",
            budget = RunBudget.Tender(7L, BigDecimal("3.00")),
        )

        assertThat(client.calls).isEqualTo(1)
    }

    @Test
    fun `an import has no budget breaker until one is configured`() {
        every { repo.totalCostForIngest(9L) } returns BigDecimal("99.00")
        val client = ScriptedClient(listOf(ok()))

        router(guard = BudgetGuard(repo)).call(   // catalogBudgetUsd defaults to 0 = no breaker
            task = "parse_catalog_chunk",
            default = client,
            systemPrompt = "sys",
            userMessage = "user",
            budget = RunBudget.Ingest(9L),
        )

        assertThat(client.calls).isEqualTo(1)
    }

    @Test
    fun `a configured import budget stops the import`() {
        every { repo.totalCostForIngest(9L) } returns BigDecimal("12.00")
        every { repo.countUnpricedForIngest(9L) } returns 0L

        assertThatThrownBy {
            router(guard = BudgetGuard(repo, BigDecimal("10.00"))).call(
                task = "parse_catalog_chunk",
                default = ScriptedClient(listOf(ok())),
                systemPrompt = "sys",
                userMessage = "user",
                budget = RunBudget.Ingest(9L),
            )
        }.isInstanceOf(BudgetExceededException::class.java)
    }

    @Test
    fun `an unpriced call makes the budget blind, and the guard says so rather than reading zero`() {
        // Every call ran on a model with no price, so the sum is 0 and the breaker would never trip.
        every { repo.totalCostForTender(7L) } returns BigDecimal.ZERO
        every { repo.countUnpricedForTender(7L) } returns 40L
        val guard = BudgetGuard(repo)

        guard.checkTender(7L, BigDecimal("3.00"))   // does not throw: nothing measurable has been spent

        // The warning is the contract here; what is asserted is that a zero sum is not taken as a cheap run,
        // so the count of unpriced calls has to be read on every check.
        io.mockk.verify { repo.countUnpricedForTender(7L) }
    }

    // ----------------------------------------------------------- telemetry

    @Test
    fun `the row records the model that actually answered, with its cost and prompt version`() {
        val client = ScriptedClient(listOf(ok()))

        router().call("parse_catalog_chunk", client, "sys", "user", promptVersion = "catalog-v4", ingestId = 3L)

        val call = recorded.single()
        assertThat(call.task).isEqualTo("parse_catalog_chunk")
        assertThat(call.model).isEqualTo("model-a")
        assertThat(call.provider).isEqualTo("testing")
        assertThat(call.promptVersion).isEqualTo("catalog-v4")
        assertThat(call.ingestId).isEqualTo(3L)
        // 1,000 x $1/M + 2,000 x $2/M
        assertThat(call.costUsd).isEqualByComparingTo(BigDecimal("0.005000"))
    }

    @Test
    fun `a telemetry failure never breaks the call`() {
        every { repo.save(any()) } throws RuntimeException("database is down")
        val client = ScriptedClient(listOf(ok()))

        val response = router().call("parse_tender_lines", client, "sys", "user")

        assertThat(response.text).isEqualTo("""{"ok":true}""")
    }
}
