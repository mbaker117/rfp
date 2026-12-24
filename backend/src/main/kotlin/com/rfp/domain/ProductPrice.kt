package com.rfp.domain

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

@Entity @Table(name = "product_price")
data class ProductPrice(
    @Id
    val productId: Long,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", insertable = false, updatable = false)
    val product: Product? = null,
    val price: BigDecimal? = null,
    val currency: String = "JOD",
    val asOf: LocalDate? = null,
    val sourceFile: String? = null,
    val sourceUrl: String? = null,
    val extractionMethod: String? = null,
    val observedAt: Instant? = null
)
