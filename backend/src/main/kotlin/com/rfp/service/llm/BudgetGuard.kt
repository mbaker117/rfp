package com.rfp.service.llm

import com.rfp.repository.LlmCallRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Thrown when a run has spent its budget. The caller delivers what it has: partial results plus review tasks
 * (§5.3), never a silently truncated answer presented as complete.
 */
class BudgetExceededException(
    val spentUsd: BigDecimal,
    val budgetUsd: BigDecimal,
    scope: String,
) : RuntimeException(
    "LLM budget exhausted for $scope: spent \$$spentUsd of \$$budgetUsd. " +
        "Results so far are kept; the rest needs a higher budget or a cheaper route."
)

/**
 * The per-run cost circuit breaker (spec §5.3): at 80% of the budget it warns, at 100% it stops.
 *
 * It reads `llm_call`, which is why telemetry (P0.1) had to land first — the breaker is only as honest as the
 * cost rows behind it. Two consequences follow, and both are deliberate:
 *
 * - A model with no configured price records a **null** cost, not zero. Such a call is invisible to the sum, so
 *   the guard counts it separately and reports it: a breaker that never trips because nothing was priced must
 *   not be mistaken for a cheap run.
 * - The sum is of calls already made. A single call cannot be stopped halfway, so the breaker catches the *next*
 *   one. The budget is therefore a ceiling with one call of slack, which is what "catch pathology" (§8.3) needs.
 */
@Component
class BudgetGuard(
    private val llmCallRepo: LlmCallRepository? = null,
    /** Catalog imports have no budget by default: the spec sets one per tender (§5.3) and none per import. */
    @Value("\${rfp.llm.catalog-budget-usd:0}") private val catalogBudgetUsd: BigDecimal = BigDecimal.ZERO,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Runs whose 80% warning has already been logged, so the alert fires once rather than per call. */
    private val warned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Checks a tender's spend against [budgetUsd] before another call is made.
     *
     * @throws BudgetExceededException at or over 100%.
     */
    fun checkTender(tenderId: Long, budgetUsd: BigDecimal) = check(
        scope = "tender $tenderId",
        budgetUsd = budgetUsd,
        spend = { llmCallRepo?.totalCostForTender(tenderId) },
        unpriced = { llmCallRepo?.countUnpricedForTender(tenderId) ?: 0 },
    )

    /** The same for a catalog import; no-op while `rfp.llm.catalog-budget-usd` is zero. */
    fun checkIngest(ingestId: Long) = check(
        scope = "catalog import $ingestId",
        budgetUsd = catalogBudgetUsd,
        spend = { llmCallRepo?.totalCostForIngest(ingestId) },
        unpriced = { llmCallRepo?.countUnpricedForIngest(ingestId) ?: 0 },
    )

    private fun check(scope: String, budgetUsd: BigDecimal, spend: () -> BigDecimal?, unpriced: () -> Long) {
        if (budgetUsd <= BigDecimal.ZERO) return        // no budget configured = no breaker
        val spent = spend() ?: return                   // no telemetry (unit tests) = nothing to measure

        // Say so before anything else: the figures below are a floor, not the spend, when calls went unpriced.
        val blind = unpriced()
        if (blind > 0 && warned.add("$scope:unpriced")) {
            log.warn(
                "LLM spend for {} counts only priced calls: {} call(s) ran on a model with no configured " +
                    "rfp.llm.prices entry, so the budget breaker is measuring less than was actually spent",
                scope, blind
            )
        }

        if (spent >= budgetUsd) throw BudgetExceededException(spent, budgetUsd, scope)

        val pct = spent.multiply(BigDecimal(100)).divide(budgetUsd, 0, RoundingMode.DOWN)
        if (pct >= BigDecimal(80) && warned.add(scope)) {
            log.warn("LLM spend for {} is {}% of its \${} budget (\${} spent)", scope, pct, budgetUsd, spent)
        }
    }

    /** Clears the one-shot alerts for a run, so a re-run with a raised budget warns again. */
    fun resetAlert(scope: String) {
        warned.remove(scope)
        warned.remove("$scope:unpriced")
    }
}
