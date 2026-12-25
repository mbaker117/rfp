package com.rfp.repository

import com.rfp.domain.ProductDatasheet
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface ProductDatasheetRepository : JpaRepository<ProductDatasheet, Long> {
    /** This tender's own sheets and the catalog's. */
    @Query("select d from ProductDatasheet d where d.productId in :products and (d.tenderId = :tender or d.tenderId is null)")
    fun findFor(@Param("products") products: Collection<Long>, @Param("tender") tender: Long): List<ProductDatasheet>
    fun findByTenderId(tenderId: Long): List<ProductDatasheet>
}
