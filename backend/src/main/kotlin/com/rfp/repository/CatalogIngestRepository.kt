package com.rfp.repository

import com.rfp.domain.CatalogIngest
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional

interface CatalogIngestRepository : JpaRepository<CatalogIngest, Long> {
    fun findByStatus(status: String): List<CatalogIngest>
    fun existsByDocumentIdAndStatus(documentId: Long, status: String): Boolean

    /** 1 for the one caller that may go on with the run. */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update CatalogIngest i set i.status = 'RUNNING' where i.id = :id and i.status = 'WAITING'")
    fun claimWaiting(id: Long): Int

    fun findBySupplierId(supplierId: Long): List<CatalogIngest>
}
