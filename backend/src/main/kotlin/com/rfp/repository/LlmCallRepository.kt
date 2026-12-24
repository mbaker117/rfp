package com.rfp.repository

import com.rfp.domain.LlmCall
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal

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
}
