package com.rfp.repository

import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface ProductAttributeRepository : JpaRepository<ProductAttribute, Long> {

    fun findByProductId(productId: Long): List<ProductAttribute>

    fun findByProductIdAndAttrDefId(productId: Long, attrDefId: Long): ProductAttribute?

    fun findByProductIdIn(productIds: Collection<Long>): List<ProductAttribute>

    /**
     * §4.2 A6 validates anchor presence, and A7 shows the reviewer a source crop taken from the anchor — so a
     * value with no anchor cannot be reviewed, only accepted on faith. Human values need none: the human *is*
     * the provenance.
     */
    @Query(
        """
        select a from ProductAttribute a
        where a.sourceAnchor is null and a.provenance <> com.rfp.domain.Provenance.HUMAN
        """
    )
    fun findUnanchored(): List<ProductAttribute>

    @Query("select count(a) from ProductAttribute a where a.provenance = :provenance")
    fun countByProvenance(provenance: Provenance): Long

    /** §4.4 measures attribute completeness per class, which needs the count of products that have a value. */
    @Query(
        """
        select count(distinct a.productId) from ProductAttribute a
        where a.attrDefId = :attrDefId
        """
    )
    fun countProductsWithAttribute(attrDefId: Long): Long

    fun deleteByProductId(productId: Long)
}
