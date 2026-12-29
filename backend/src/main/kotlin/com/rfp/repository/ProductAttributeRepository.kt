package com.rfp.repository

import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional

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

    /** Before [handOver]: where a product has a value under both definitions and only that of [from] is a person's, that of [to] goes. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(nativeQuery = true, value = """DELETE FROM product_attribute t USING product_attribute f
        WHERE t.attr_def_id = :to AND f.attr_def_id = :from AND f.product_id = t.product_id AND f.provenance = 'human' AND t.provenance <> 'human'""")
    fun dropUnconfirmed(from: Long, to: Long): Int

    /**
     * Hands the values of definition [from] to [to], where a product has none there. Deleting a definition deletes its values,
     * among them what a person confirmed.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(nativeQuery = true, value = """UPDATE product_attribute f SET attr_def_id = :to WHERE f.attr_def_id = :from
        AND NOT EXISTS (SELECT 1 FROM product_attribute t WHERE t.attr_def_id = :to AND t.product_id = f.product_id)""")
    fun handOver(from: Long, to: Long): Int
}
