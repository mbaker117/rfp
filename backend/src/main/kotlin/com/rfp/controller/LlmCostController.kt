package com.rfp.controller

import com.rfp.repository.LlmCallRepository
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant

/** [cachedShare]: how much of the prompts came out of the provider's cache, between 0 and 1. */
data class TaskCost(val task: String, val model: String, val calls: Long, val failed: Long, val unpriced: Long, val inputTokens: Long, val outputTokens: Long, val cachedShare: Double, val usd: BigDecimal)
/** [perItem]: per tender line or per product; null when there are none. */
data class RunCost(val id: Long, val name: String, val items: Long, val usd: BigDecimal, val perItem: BigDecimal?, val budgetUsd: BigDecimal?, val unpriced: Long)
data class RunSummary(val runs: Int, val averageUsd: BigDecimal?, val medianUsd: BigDecimal?, val highestUsd: BigDecimal?, val perItemUsd: BigDecimal?, val overBudget: Int, val top: List<RunCost>)
data class LlmCost(val days: Int, val usd: BigDecimal, val unpriced: Long, val tasks: List<TaskCost>, val tenders: RunSummary, val imports: RunSummary)

/** What the models cost, per task, per tender and per catalog product (§8.2). */
@RestController
@RequestMapping("/admin/llm-cost")
@PreAuthorize("hasRole('ADMIN')")
class LlmCostController(private val calls: LlmCallRepository) {

    @GetMapping
    fun cost(@RequestParam(defaultValue = "30") days: Int): LlmCost {
        val span = days.coerceIn(1, 3650)
        val since = Instant.now().minus(Duration.ofDays(span.toLong()))
        val tasks = calls.spendByTask(since).map { r ->
            val (full, cached, written) = listOf(5, 6, 7).map { r[it].long() }
            val prompt = full + cached + written
            TaskCost(r[0] as String, r[1] as String, r[2].long(), r[3].long(), r[4].long(), prompt, r[8].long(), if (prompt == 0L) 0.0 else cached.toDouble() / prompt, r[9] as BigDecimal)
        }.sortedByDescending { it.usd }
        return LlmCost(span, tasks.sumOf { it.usd }, tasks.sumOf { it.unpriced }, tasks,
            summary(calls.spendByTender(since).map { run(it[0], it[1] as String?, it[3], it[4], it[2] as BigDecimal?, it[5]) }),
            summary(calls.spendByImport(since).map { run(it[0], listOfNotNull(it[2], it[1]).joinToString(": "), it[3], it[4], null, it[5]) }))
    }

    private fun run(id: Any?, name: String?, items: Any?, usd: Any?, budget: BigDecimal?, unpriced: Any?) =
        RunCost(id.long(), name.orEmpty(), items.long(), usd as BigDecimal, per(usd, items.long()), budget, unpriced.long())

    /** [runs] are the dearest first. */
    private fun summary(runs: List<RunCost>) = RunSummary(
        runs = runs.size, averageUsd = per(runs.sumOf { it.usd }, runs.size.toLong()), medianUsd = runs.getOrNull(runs.size / 2)?.usd, highestUsd = runs.firstOrNull()?.usd,
        perItemUsd = runs.filter { it.items > 0 }.let { r -> per(r.sumOf { it.usd }, r.sumOf { it.items }) },
        overBudget = runs.count { it.budgetUsd != null && it.budgetUsd.signum() > 0 && it.usd >= it.budgetUsd }, top = runs.take(TOP),
    )

    private fun per(usd: BigDecimal, n: Long): BigDecimal? = if (n == 0L) null else usd.divide(BigDecimal(n), 6, RoundingMode.HALF_UP)
    private fun Any?.long(): Long = (this as? Number)?.toLong() ?: 0

    private companion object { const val TOP = 20 }
}
