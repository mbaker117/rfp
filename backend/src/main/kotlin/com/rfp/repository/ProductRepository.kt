package com.rfp.repository

import com.rfp.domain.Product
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface ProductRepository : JpaRepository<Product, Long> {
    fun findBySupplierIdInAndIsStaleAndNameIgnoreCase(
        supplierIds: List<Long>, isStale: Boolean, name: String
    ): List<Product>
    fun findBySupplierIdInAndIsStaleAndMpnIgnoreCase(
        supplierIds: List<Long>, isStale: Boolean, mpn: String
    ): List<Product>
    fun findBySupplierIdInAndIsStaleAndProductClassId(
        supplierIds: List<Long>, isStale: Boolean, classId: Long
    ): List<Product>
    fun findBySupplierIdAndMpnIgnoreCase(supplierId: Long, mpn: String): Product?
    fun findBySupplierIdAndNameIgnoreCase(supplierId: Long, name: String): Product?
    fun findBySupplierId(supplierId: Long): List<Product>
    @Query("select distinct p.supplier.id from Product p")
    fun supplierIds(): List<Long>
    fun existsBySupplierId(supplierId: Long): Boolean
    fun findByProductClassId(classId: Long): List<Product>

    /**
     * Up to [perClass] distinct product names of each class, as `[class_id, name]`. Ordered by a hash of the name, so
     * the sample is spread over the class and stays the same until the class gains a name that sorts into it.
     */
    @Query(
        value = """
            SELECT class_id, name FROM (
                SELECT class_id, name, row_number() OVER (PARTITION BY class_id ORDER BY md5(name)) AS position
                FROM (SELECT DISTINCT class_id, name FROM product WHERE class_id IN (:classIds)) names
            ) ranked WHERE position <= :perClass ORDER BY class_id, position
        """,
        nativeQuery = true
    )
    fun sampleNamesByClass(classIds: Collection<Long>, perClass: Int): List<Array<Any>>

    // Catalog upload matching: lists, because generic names and shared part numbers can legitimately repeat.
    fun findAllBySupplierIdAndMpnIgnoreCase(supplierId: Long, mpn: String): List<Product>
    fun findAllBySupplierIdAndNameIgnoreCase(supplierId: Long, name: String): List<Product>

    /** Supplier's own item/SKU number stored in the attributes bag; indexed by V12. */
    @Query(
        value = "SELECT * FROM product WHERE supplier_id = :supplierId AND upper(attributes->>'item_no') = upper(:itemNo)",
        nativeQuery = true
    )
    fun findAllBySupplierIdAndItemNo(supplierId: Long, itemNo: String): List<Product>
    fun findBySupplierIdAndIdentityKey(supplierId: Long, identityKey: String): Product?

    @Query(
        value = """
            SELECT p FROM Product p
            JOIN FETCH p.supplier
            LEFT JOIN FETCH p.productClass
            WHERE (:q IS NULL OR :q = ''
                   OR LOWER(p.name) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(COALESCE(p.mpn,'')) LIKE LOWER(CONCAT('%', :q, '%')))
        """,
        countQuery = """
            SELECT COUNT(p) FROM Product p
            WHERE (:q IS NULL OR :q = ''
                   OR LOWER(p.name) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(COALESCE(p.mpn,'')) LIKE LOWER(CONCAT('%', :q, '%')))
        """
    )
    fun searchByNameOrMpn(q: String?, pageable: Pageable): Page<Product>

    @Query(
        value = """
            SELECT p FROM Product p
            JOIN FETCH p.supplier
            LEFT JOIN FETCH p.productClass
            WHERE p.supplier.id = :supplierId
              AND (:q IS NULL OR :q = ''
                   OR LOWER(p.name) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(COALESCE(p.mpn,'')) LIKE LOWER(CONCAT('%', :q, '%')))
        """,
        countQuery = """
            SELECT COUNT(p) FROM Product p
            WHERE p.supplier.id = :supplierId
              AND (:q IS NULL OR :q = ''
                   OR LOWER(p.name) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(COALESCE(p.mpn,'')) LIKE LOWER(CONCAT('%', :q, '%')))
        """
    )
    fun searchBySupplierAndNameOrMpn(supplierId: Long, q: String?, pageable: Pageable): Page<Product>
}
