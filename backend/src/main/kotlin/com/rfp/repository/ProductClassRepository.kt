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

    /** Property name and spelling, the commonest first, for every value of the class's products that is [phrase] once only its letters and digits are kept. */
    @org.springframework.data.jpa.repository.Query(
        value = """SELECT a.key, a.value FROM product p, jsonb_each_text(CASE WHEN jsonb_typeof(p.attributes) = 'object' THEN p.attributes ELSE '{}' END) a
                   WHERE p.class_id = :id AND regexp_replace(lower(a.value), '[^a-z0-9]', '', 'g') = :phrase
                   GROUP BY a.key, a.value ORDER BY count(*) DESC, a.key, a.value""",
        nativeQuery = true,
    )
    fun propertiesStating(@org.springframework.data.repository.query.Param("id") classId: Long, @org.springframework.data.repository.query.Param("phrase") phrase: String): List<Array<Any>>
}
