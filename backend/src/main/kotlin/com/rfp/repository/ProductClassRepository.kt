package com.rfp.repository

import com.rfp.domain.ProductClass
import org.springframework.data.jpa.repository.JpaRepository

interface ProductClassRepository : JpaRepository<ProductClass, Long> {
    fun findByNameIgnoreCase(name: String): ProductClass?

    /** Product id and class id, for those that have a class. */
    @org.springframework.data.jpa.repository.Query("select p.id, p.productClass.id from Product p where p.id in :ids and p.productClass is not null")
    fun classesOf(@org.springframework.data.repository.query.Param("ids") productIds: Collection<Long>): List<Array<Any>>

    /** Class id and property name, for every property at least one product of the class states. */
    @org.springframework.data.jpa.repository.Query(
        value = """SELECT p.class_id, a.key FROM product p, jsonb_each(CASE WHEN jsonb_typeof(p.attributes) = 'object' THEN p.attributes ELSE '{}' END) a
                   WHERE p.class_id IN (:ids) AND a.value <> 'null'
                   UNION SELECT p.class_id, d.name FROM product_attribute x JOIN product p ON p.id = x.product_id JOIN attribute_def d ON d.id = x.attr_def_id
                   WHERE p.class_id IN (:ids)""",
        nativeQuery = true,
    )
    fun propertiesInUse(@org.springframework.data.repository.query.Param("ids") classIds: Collection<Long>): List<Array<Any>>
}
