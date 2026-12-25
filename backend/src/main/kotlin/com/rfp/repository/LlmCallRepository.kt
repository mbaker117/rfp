package com.rfp.repository

import com.rfp.domain.LlmCall
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal
import java.time.Instant

interface LlmCallRepository : JpaRepository<LlmCall, Long> {

    /** Spend on one run: the §5.3 cost guard needs this before each further call, not at the end. */
    @Query("select coalesce(sum(c.costUsd), 0) from LlmCall c where c.tenderId = :tenderId")
    fun totalCostForTender(tenderId: Long): BigDecimal

    @Query("select coalesce(sum(c.costUsd), 0) from LlmCall c where c.ingestId = :ingestId")
    fun totalCostForIngest(ingestId: Long): BigDecimal

    /**
     * Calls whose model had no configured price. The cost guard must report these: an unpriced call is invisible
     * to the sums above, so a breaker that never trips is not by itself evidence of a cheap run.
     */
    @Query("select count(c) from LlmCall c where c.tenderId = :tenderId and c.costUsd is null")
    fun countUnpricedForTender(tenderId: Long): Long

    @Query("select count(c) from LlmCall c where c.ingestId = :ingestId and c.costUsd is null")
    fun countUnpricedForIngest(ingestId: Long): Long

    fun findByTenderId(tenderId: Long): List<LlmCall>

    /** `[task, model, calls, failed, unpriced, full-rate input, cached, written to the cache, output, dollars]` since a day. */
    @Query("""select c.task, c.model, count(c), sum(case when c.failed = true then 1 else 0 end), sum(case when c.costUsd is null then 1 else 0 end),
        sum(c.inputTokens), sum(c.cachedTokens), sum(c.cacheWriteTokens), sum(c.outputTokens), coalesce(sum(c.costUsd), 0)
        from LlmCall c where c.createdAt >= :since group by c.task, c.model""")
    fun spendByTask(since: Instant): List<Array<Any>>

    /** `[tender, file, budget, lines, dollars, unpriced]`. */
    @Query("""select t.id, t.filename, t.budgetUsd, (select count(l) from TenderLine l where l.tender.id = t.id), coalesce(sum(c.costUsd), 0), sum(case when c.costUsd is null then 1 else 0 end)
        from LlmCall c join Tender t on t.id = c.tenderId where c.createdAt >= :since group by t.id, t.filename, t.budgetUsd order by coalesce(sum(c.costUsd), 0) desc""")
    fun spendByTender(since: Instant): List<Array<Any?>>

    /** `[import, file, supplier, products, dollars, unpriced]`. */
    @Query("""select i.id, i.filename, s.name, i.itemsFound, coalesce(sum(c.costUsd), 0), sum(case when c.costUsd is null then 1 else 0 end)
        from LlmCall c join CatalogIngest i on i.id = c.ingestId join i.supplier s where c.createdAt >= :since group by i.id, i.filename, s.name, i.itemsFound order by coalesce(sum(c.costUsd), 0) desc""")
    fun spendByImport(since: Instant): List<Array<Any?>>
}
