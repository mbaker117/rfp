package com.rfp.repository

import com.rfp.domain.MatchResult
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface MatchResultRepository : JpaRepository<MatchResult, Long> {
    fun findByLineId(lineId: Long): MatchResult?
    /** In document order. */
    @Query("select m from MatchResult m where m.line.tender.id = :tenderId order by m.line.position, m.line.id")
    fun findByLineTenderId(@Param("tenderId") tenderId: Long): List<MatchResult>

    @Transactional
    @Modifying
    fun deleteByLineId(lineId: Long)

    @Transactional
    @Modifying
    fun deleteByLineTenderId(tenderId: Long)
}
