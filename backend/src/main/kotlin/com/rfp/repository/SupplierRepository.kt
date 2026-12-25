package com.rfp.repository

import com.rfp.domain.Supplier
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface SupplierRepository : JpaRepository<Supplier, Long> {
    /** Held until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Supplier s where s.id = :id")
    fun lock(id: Long): Supplier?

    fun findByNameIgnoreCase(name: String): Supplier?
    // Includes suppliers that have never been scraped (lastScrapedAt IS NULL)
    fun findByLastScrapedAtBeforeOrLastScrapedAtIsNull(cutoff: Instant): List<Supplier>
}
