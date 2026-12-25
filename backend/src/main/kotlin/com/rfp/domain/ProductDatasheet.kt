package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.TenantId
import java.time.Instant
import java.util.UUID

/** Pages [pageFrom] to [pageTo] of a stored file show the product. For one tender, or for all when [tenderId] is null. */
@Entity
@Table(name = "product_datasheet")
data class ProductDatasheet(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val productId: Long,
    val tenderId: Long? = null,
    val documentId: Long,
    val pageFrom: Int,
    val pageTo: Int,
    val createdBy: Long? = null,
    val createdAt: Instant = Instant.now(),
)
