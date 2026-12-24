package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant

@Entity @Table(name = "product_class")
data class ProductClass(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val name: String,
    val autoCreated: Boolean = false,
    val createdAt: Instant = Instant.now()
)
