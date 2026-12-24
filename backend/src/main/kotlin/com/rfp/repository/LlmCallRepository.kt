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

    fun findByTenderId(tenderId: Long): List<LlmCall>
}
