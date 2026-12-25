package com.rfp.repository

import com.rfp.domain.Correction
import com.rfp.domain.MatchAlias
import com.rfp.domain.MatchDecision
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface CorrectionRepository : JpaRepository<Correction, Long> {
    fun findByLineIdOrderById(lineId: Long): List<Correction>

    @Query("select c.reason, count(c) from Correction c group by c.reason")
    fun countByReason(): List<Array<Any>>
}

interface MatchAliasRepository : JpaRepository<MatchAlias, Long> {
    fun findByStatus(status: String): List<MatchAlias>
    fun findByAlias(alias: String): List<MatchAlias>
}

interface MatchDecisionRepository : JpaRepository<MatchDecision, Long> {
    fun findByLineId(lineId: Long): MatchDecision?

    @Query("select d from MatchDecision d where d.lineId in (select l.id from TenderLine l where l.tender.id = :tenderId)")
    fun findByTenderId(@Param("tenderId") tenderId: Long): List<MatchDecision>

    @Transactional
    @Modifying
    @Query("delete from MatchDecision d where d.lineId = :lineId")
    fun deleteByLineId(@Param("lineId") lineId: Long): Int
}
