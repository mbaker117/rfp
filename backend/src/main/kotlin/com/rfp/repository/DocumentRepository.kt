package com.rfp.repository

import com.rfp.domain.Document
import org.springframework.data.jpa.repository.JpaRepository

interface DocumentRepository : JpaRepository<Document, Long> {
    /** Tenant-scoped by `@TenantId`, so this is "has *this tenant* seen these bytes". */
    fun findByFileHash(fileHash: String): Document?

    fun findBySupplierId(supplierId: Long): List<Document>
}
