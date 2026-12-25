package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.TenantId
import java.io.Serializable
import java.time.Instant
import java.util.UUID

/** What a person says once about a tender's documents (§7). */
@Entity
@Table(name = "document_setup")
data class DocumentSetup(
    @Id
    val tenderId: Long,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val projectName: String? = null,
    val projectRef: String? = null,
    /** The company that submits the offer. */
    val bidder: String? = null,
    val signatory: String? = null,
    /** `en` or `ar`. */
    val language: String = "en",
    /** `latin` or `arabic`: how quantities and page numbers are written. */
    val digits: String = "latin",
    /** A product without a data sheet is shown by its catalog page. */
    val catalogPages: Boolean = false,
    val updatedAt: Instant = Instant.now(),
)

/** One prepared set of files. Never changed: a correction makes the next revision. */
@Entity
@Table(name = "document_revision")
data class DocumentRevision(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val tenderId: Long,
    val revision: Int,
    val draft: Boolean,
    val inputHash: String,
    val snapshot: String,
    val createdBy: Long?,
    val createdAt: Instant = Instant.now(),
)

data class DocumentRevisionFileId(val revisionId: Long = 0, val kind: String = "") : Serializable

@Entity
@Table(name = "document_revision_file")
@IdClass(DocumentRevisionFileId::class)
data class DocumentRevisionFile(@Id val revisionId: Long, @Id val kind: String, val documentId: Long)

/** The cover letter as it stands: a draft until a person approves it. */
@Entity
@Table(name = "document_letter")
data class DocumentLetter(
    @Id
    val tenderId: Long,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val body: String,
    val language: String,
    /** `model`, `standard` (made here, without a model) or `human`. */
    val source: String,
    val factsHash: String,
    val approvedBy: Long? = null,
    val approvedAt: Instant? = null,
    val updatedAt: Instant = Instant.now(),
)

/** The company's own layout for one kind of document in one language. */
@Entity
@Table(name = "document_template")
data class DocumentTemplate(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    /** `letter`, `matrix_docx`, `matrix_xlsx` or `quote`. */
    val kind: String,
    val language: String,
    val name: String,
    val documentId: Long,
    val active: Boolean = true,
    val createdBy: Long? = null,
    val createdAt: Instant = Instant.now(),
)
