package com.rfp.service.llm

import com.rfp.domain.LlmCall
import com.rfp.repository.LlmCallRepository
import com.rfp.service.Batching
import com.rfp.service.LlmClient
import com.rfp.service.LlmException
import com.rfp.service.LlmImage
import com.rfp.service.LlmResponse
import com.rfp.service.ModelPricing
import com.rfp.service.PromptCaching
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.io.IOException
import java.math.BigDecimal
import kotlin.random.Random

/**
 * The model router (spec §8, P0.2): one place that decides **which** model answers a task, **how often** it may
 * be retried, **what answers instead** when it cannot, and **what every attempt cost**.
 *
 * Everything it enforces is a spec rule that code has to own, because a prompt cannot:
 *
 * - **Routing is configuration** (§0): a task's ladder comes from `rfp.llm.routes`, never from a model string at
 *   a call site. A task with no route runs on the configured client, exactly as before routing existed.
 * - **Bounded everything** (rule 7, §8.2): at most [maxAttempts] attempts per model, retried only on transport
 *   errors, with exponential backoff and jitter. A 4xx that is not 408/429 is the provider saying *no* — it is
 *   fatal at once, so a bad key or a blocked account fails in one call instead of three.
 * - **Fallback, then escalation** (§8.1): a model that cannot answer hands to the next rung. Escalation is the
 *   last rung and is per-call — the caller escalates one window, never the whole document (§5.3).
 * - **The cost breaker** (§5.3): budget is checked *before* each attempt, so an exhausted run stops instead of
 *   buying one more answer it cannot afford.
 * - **Telemetry on every attempt** (§8.2): each attempt writes an `llm_call` row, the failed ones included —
 *   they burned tokens, and a fallback that fires constantly is only visible if its failures are recorded.
 *
 * Telemetry lives here rather than in the caller because only the router knows which model actually answered.
 */
@Component
class ModelRouter(
    private val factory: LlmClientFactory? = null,
    private val modelRoutes: ModelRoutes = ModelRoutes(),
    private val budgetGuard: BudgetGuard? = null,
    private val llmCallRepo: LlmCallRepository? = null,
    private val pricing: ModelPricing? = null,
    /** Spec rule 7: at most 2 attempts per LLM stage. */
    @Value("\${rfp.llm.max-attempts:2}") private val maxAttempts: Int = 2,
    @Value("\${rfp.llm.retry-base-delay-ms:1000}") private val retryBaseDelayMs: Long = 1_000,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * How a backoff is waited out. A property rather than a constructor parameter so that Spring has nothing
     * ambiguous to resolve when it builds this bean; tests replace it to avoid sleeping for real.
     */
    internal var sleeper: (Long) -> Unit = { Thread.sleep(it) }

    /** Routes already reported as unreachable, so the warning is logged once rather than on every lookup. */
    private val keyWarnings = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Runs [task] against its route and returns the first answer.
     *
     * [default] is the client for a task with no configured route — the single client the application is
     * configured with, or the judgment client for the judgment tasks.
     *
     * [budget] is checked before each attempt when given; null means this call belongs to no budgeted run.
     */
    fun call(
        task: String,
        default: LlmClient,
        systemPrompt: String,
        userMessage: String,
        promptVersion: String? = null,
        budget: RunBudget? = null,
        tenderId: Long? = null,
        ingestId: Long? = null,
        image: LlmImage? = null,
    ): LlmResponse {
        val ladder = ladderFor(task, default).filter { image == null || it.readsImages }
        if (ladder.isEmpty()) throw NoVisionModelException(task)
        var lastError: Exception? = null

        for ((rung, client) in ladder.withIndex()) {
            if (rung > 0) log.info("Task {} falling back to {} ({})", task, client.modelId(), rungName(rung))
            for (attempt in 1..maxAttempts) {
                budget?.check(budgetGuard)        // before the attempt: an exhausted run buys nothing more
                try {
                    return record(task, client, promptVersion, tenderId, ingestId) {
                        if (client is PromptCaching && task in REPEATED) client.callCaching(systemPrompt, userMessage, image)
                        else if (image == null) client.callDetailed(systemPrompt, userMessage)
                        else client.callWithImage(systemPrompt, userMessage, image)
                    }
                } catch (e: Exception) {
                    lastError = e
                    if (e is BudgetExceededException) throw e     // the run is over; no other model is cheaper
                    if (!retryable(e)) {
                        // The provider refused outright (bad key, blocked account, malformed request). Another
                        // model on the same ladder would usually refuse too, but a different provider might not,
                        // so the ladder continues while the attempts on this one stop.
                        log.warn("Task {} on {}: {} - not retryable", task, client.modelId(), e.message)
                        break
                    }
                    if (attempt < maxAttempts) {
                        val delay = backoffMs(attempt)
                        log.warn(
                            "Task {} on {} failed (attempt {}/{}): {} - retrying in {}ms",
                            task, client.modelId(), attempt, maxAttempts, e.message, delay
                        )
                        sleeper(delay)
                    }
                }
            }
        }
        throw lastError ?: LlmException("Task $task had no model to run on")
    }

    /** The client for a batch of [task], or null when the model that leads its ladder offers none. */
    fun batching(task: String, default: LlmClient): Batching? = ladderFor(task, default).first() as? Batching

    /** The rows for a batch's answers. They come at once and hours later, so they have no latency of their own. */
    fun recordBatch(task: String, client: LlmClient, promptVersion: String?, answers: Collection<LlmResponse?>, ingestId: Long?) =
        answers.forEach { save(task, client, promptVersion, it, 0, if (it == null) "No answer in the batch" else null, null, ingestId, batch = true) }

    /**
     * The models [task] would be answered by, as a string for a cache key. §8.2 makes the idempotency key
     * *content hash + prompt version + model*: once a task can be routed, an answer cached under the content
     * alone could be served for a model that never produced it.
     */
    fun modelsFor(task: String, default: LlmClient): String =
        ladderFor(task, default).joinToString(",") { it.modelId() }

    /** The models this task will be tried on, in order. Public so a startup check and tests can read the table. */
    fun ladderFor(task: String, default: LlmClient): List<LlmClient> {
        val route = modelRoutes.routeFor(task) ?: return listOf(default)
        val clients = route.ladder.mapNotNull { target ->
            when {
                factory == null -> null
                !factory.hasKeyFor(target) -> {
                    // Once per task and target: this is read on every cache lookup too, and a key does not
                    // appear mid-run, so repeating it would bury the rest of the log.
                    if (keyWarnings.add("$task:$target")) {
                        log.warn("Route for task {} names {} but that provider has no API key; skipping", task, target)
                    }
                    null
                }
                else -> factory.clientFor(target)
            }
        }
        // A route that resolves to nothing must not silently stop the task: the configured client still answers.
        return clients.ifEmpty { listOf(default) }
    }

    /** Exponential backoff with jitter (§8.2), so retries from parallel chunks do not all arrive together. */
    private fun backoffMs(attempt: Int): Long {
        val ceiling = retryBaseDelayMs shl (attempt - 1)
        return Random.nextLong(retryBaseDelayMs / 2, ceiling + 1)
    }

    /**
     * Transport failures and the provider's own "try again" codes are worth another attempt. Everything else —
     * 400 malformed, 401/403 key or permission, 404 unknown model — will fail identically a second time.
     */
    internal fun retryable(e: Exception): Boolean {
        if (e is BudgetExceededException) return false          // out of money: retrying only spends more
        if (e is IOException) return true                       // socket, DNS, timeout
        val code = HTTP_CODE.find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            ?: return e is LlmException                         // an LlmException with no code: empty answer, etc.
        return code in RETRYABLE_CODES || code >= 500
    }

    private fun rungName(rung: Int) = if (rung == 1) "fallback" else "escalation"

    /**
     * Times a call and writes its `llm_call` row. A failed call is recorded too, because it still cost tokens.
     * Telemetry must never break a pipeline, so a recording failure is logged and swallowed: a missing row is a
     * gap in reporting, not a lost import.
     */
    private fun record(
        task: String,
        client: LlmClient,
        promptVersion: String?,
        tenderId: Long?,
        ingestId: Long?,
        body: () -> LlmResponse,
    ): LlmResponse {
        val started = System.currentTimeMillis()
        try {
            val response = body()
            save(task, client, promptVersion, response, System.currentTimeMillis() - started, null, tenderId, ingestId)
            return response
        } catch (e: Exception) {
            save(task, client, promptVersion, null, System.currentTimeMillis() - started, e.message, tenderId, ingestId)
            throw e
        }
    }

    private fun save(
        task: String,
        client: LlmClient,
        promptVersion: String?,
        response: LlmResponse?,
        ms: Long,
        error: String?,
        tenderId: Long?,
        ingestId: Long?,
        batch: Boolean = false,
    ) {
        val repo = llmCallRepo ?: return
        try {
            val model = client.modelId()
            val inTokens = response?.inputTokens ?: 0
            val outTokens = response?.outputTokens ?: 0
            repo.save(
                LlmCall(
                    task = task,
                    model = model,
                    provider = client.providerName(),
                    promptVersion = promptVersion,
                    inputTokens = inTokens,
                    outputTokens = outTokens,
                    cachedTokens = response?.cachedTokens ?: 0,
                    cacheWriteTokens = response?.cacheWriteTokens ?: 0,
                    costUsd = pricing?.costUsd(model, inTokens, outTokens, response?.cachedTokens ?: 0, response?.cacheWriteTokens ?: 0, batch),
                    batch = batch,
                    latencyMs = ms.toInt(),
                    truncated = response?.truncated ?: false,
                    failed = error != null,
                    errorMessage = error?.take(512),
                    tenderId = tenderId,
                    ingestId = ingestId,
                )
            )
        } catch (e: Exception) {
            log.warn("Could not record llm_call for task {}: {}", task, e.message)
        }
    }

    private companion object {
        val HTTP_CODE = Regex("(?:error|HTTP)\\s+(\\d{3})", RegexOption.IGNORE_CASE)
        /**
         * Tasks asked many times in a row with the same instructions, so that the provider's prompt cache pays (§8.1).
         * A task asked once would only pay the surcharge. Prompts too short to be kept cost nothing extra.
         */
        val REPEATED = setOf("parse_catalog_chunk", "parse_tender_lines", "verify_tender_fields", "transcribe_tender_page", "rerank_products")
        val RETRYABLE_CODES = setOf(408, 409, 425, 429)
    }
}

/** The task has a picture and none of its models can look at one. */
class NoVisionModelException(task: String) :
    RuntimeException("No model for $task can read images; route it to one that can (rfp.llm.routes)")

/**
 * Which budget a call spends from. A tender has its own, configurable ceiling (`tender.budget_usd`, default $3 —
 * §5.3); a catalog import shares the one configured for imports.
 */
sealed interface RunBudget {
    fun check(guard: BudgetGuard?)

    data class Tender(val tenderId: Long, val budgetUsd: BigDecimal) : RunBudget {
        override fun check(guard: BudgetGuard?) { guard?.checkTender(tenderId, budgetUsd) }
    }

    data class Ingest(val ingestId: Long) : RunBudget {
        override fun check(guard: BudgetGuard?) { guard?.checkIngest(ingestId) }
    }
}
