package com.rfp.repository

import com.rfp.domain.StagedProduct
import org.springframework.data.jpa.repository.JpaRepository

interface StagedProductRepository : JpaRepository<StagedProduct, Long> {
    fun findByIngestId(ingestId: Long): List<StagedProduct>
}
