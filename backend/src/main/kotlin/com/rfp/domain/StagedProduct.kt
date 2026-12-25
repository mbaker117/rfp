package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.TenantId
import org.hibernate.type.SqlTypes
import java.math.BigDecimal
import java.util.UUID

/** A product as a new edition of a catalog states it, before anybody agreed to it (§4.3). */
@Entity
@Table(name = "catalog_staged_product")
data class StagedProduct(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val ingestId: Long,
    /** The live product this is an edition of. */
    val productId: Long? = null,
    val classId: Long? = null,
    val classConfidence: Float? = null,
    val name: String,
    val mpn: String? = null,
    @JdbcTypeCode(SqlTypes.JSON)
    val attributes: String = "{}",
    val price: BigDecimal? = null,
    val currency: String? = null,
    val pageFrom: Int? = null,
    val pageTo: Int? = null,
)
