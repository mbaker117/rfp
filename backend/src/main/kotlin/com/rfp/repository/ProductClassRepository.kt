package com.rfp.repository

import com.rfp.domain.ProductClass
import org.springframework.data.jpa.repository.JpaRepository

interface ProductClassRepository : JpaRepository<ProductClass, Long> {
    fun findByNameIgnoreCase(name: String): ProductClass?

    /** Product id and class id, for those that have a class. */
    @org.springframework.data.jpa.repository.Query("select p.id, p.productClass.id from Product p where p.id in :ids and p.productClass is not null")
    fun classesOf(@org.springframework.data.repository.query.Param("ids") productIds: Collection<Long>): List<Array<Any>>
}
