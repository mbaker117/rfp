package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.TenantId
import java.time.Instant
import java.util.UUID

/** The centroid of one product class under one embedding model; see V20. */
@Entity
@Table(name = "class_embedding")
class ClassEmbedding(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val classId: Long,
    val model: String,
    @Column(columnDefinition = "real[]")
    var centroid: Array<Float>,
    var contentHash: String,
    var updatedAt: Instant = Instant.now(),
)

/** Another name for a product class, and how that was decided; see V20. */
@Entity
@Table(name = "class_alias")
data class ClassAlias(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val alias: String,
    val classId: Long,
    /** Whose catalog the alias was learned from; null only for one a person confirmed, which applies to every supplier (V21). */
    val supplierId: Long? = null,
    @Convert(converter = ClassAliasSourceConverter::class)
    @Column(nullable = false)
    val source: Source,
    val confidence: Float,
    val createdAt: Instant = Instant.now(),
) {
    enum class Source { HUMAN, EMBEDDING, SELECTED, LEXICAL }
}
