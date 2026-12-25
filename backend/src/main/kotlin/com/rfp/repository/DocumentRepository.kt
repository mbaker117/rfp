package com.rfp.repository

import com.rfp.domain.Document
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface DocumentRepository : JpaRepository<Document, Long> {
    /** Tenant-scoped by `@TenantId`, so this is "has *this tenant* seen these bytes". */
    fun findByFileHash(fileHash: String): Document?

    /** Everything that would lose its source if this file went. */
    @Query(
        value = """SELECT (SELECT COUNT(*) FROM tender WHERE document_id = :id)
                        + (SELECT COUNT(*) FROM catalog_ingest WHERE document_id = :id)
                        + (SELECT COUNT(*) FROM product_attribute WHERE source_document_id = :id)
                        + (SELECT COUNT(*) FROM document_revision_file WHERE document_id = :id)
                        + (SELECT COUNT(*) FROM product_datasheet WHERE document_id = :id)
                        + (SELECT COUNT(*) FROM document_template WHERE document_id = :id)""",
        nativeQuery = true,
    )
    fun countReferences(@Param("id") id: Long): Long

    fun findBySupplierId(supplierId: Long): List<Document>
}
