package com.rfp.repository

import com.rfp.domain.Tender
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface TenderRepository : JpaRepository<Tender, Long> {
    fun findByUserIdOrderByCreatedAtDesc(userId: Long): List<Tender>

    /** Holds the tender until the transaction ends, so that two requests cannot number the same revision. */
    @Query(value = "SELECT id FROM tender WHERE id = :id FOR UPDATE", nativeQuery = true)
    fun lock(@Param("id") id: Long): Long?
}
