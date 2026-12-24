package com.rfp.repository

import com.rfp.domain.TenderLine
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

interface TenderLineRepository : JpaRepository<TenderLine, Long> {
    /** In document order. */
    @Query("select l from TenderLine l where l.tender.id = :tenderId order by l.position, l.id")
    fun findByTenderId(@Param("tenderId") tenderId: Long): List<TenderLine>

    @Transactional
    @Modifying
    fun deleteByTenderId(tenderId: Long)
}
