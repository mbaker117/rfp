package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

@Entity @Table(name = "attribute_def")
data class AttributeDef(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "class_id")
    val productClass: ProductClass,
    val name: String,
    val label: String,
    val datatype: String,   // numeric, text, bool, enum
    val matchOp: String,    // eq, gte, lte
    val canonicalUnit: String? = null,
    @Column(columnDefinition = "text[]")
    val allowedValues: Array<String> = emptyArray(),
    /** JSON object of value translations, e.g. {"Single":"1"}; applied by AttributeSchemaService.canonicalize. */
    @JdbcTypeCode(SqlTypes.JSON)
    val valueAliases: String = "{}",
    /**
     * Bounds a real value of this attribute falls within (V17, spec section 4.2 A6). A value outside them is a
     * decimal-point error rather than a product. Null means no bound is known, which is honest - a made-up bound
     * would reject real products.
     */
    val plausibleMin: java.math.BigDecimal? = null,
    val plausibleMax: java.math.BigDecimal? = null,
    /** Required for a complete record of this class; A6 checks completeness and section 4.4 gates on it. */
    val required: Boolean = false,
    /** Never set aside when looking for a product (§6.2). Null: decided by the name, see SafetyCritical. */
    val safetyCritical: Boolean? = null,
    /** False: shown with its verdict, and decides nothing (§2.1). */
    val requiredForCompliance: Boolean = true
) {
    override fun equals(other: Any?) = other is AttributeDef && id == other.id
    override fun hashCode() = id.hashCode()
}
