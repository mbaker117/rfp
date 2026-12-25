package com.rfp.service.documents

import com.rfp.domain.Document
import com.rfp.domain.DocumentTemplate
import com.rfp.repository.DocumentTemplateRepository
import com.rfp.service.AuditLog
import com.rfp.service.catalog.DocumentStore
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Keeps the company's templates. One is in use per document and language; those before it stay, for old revisions. */
@Service
open class TemplateService(private val repo: DocumentTemplateRepository, private val store: DocumentStore, private val audit: AuditLog) {

    open fun inUse(): List<DocumentTemplate> = repo.findByActiveTrueOrderByKindAscLanguageAsc()

    /** Refuses a template that breaks its contract, with everything that is wrong at once. */
    @Transactional
    open fun upload(contract: TemplateContract, language: String, file: UploadedSheet, userId: Long): DocumentTemplate {
        require(language in setOf("en", "ar")) { "A template is for 'en' or 'ar'" }
        require(file.bytes.size in 1..MAX_BYTES) { "A template is at most ${MAX_BYTES / 1_000_000} MB" }
        Templates.problems(contract, file.bytes).takeIf { it.isNotEmpty() }?.let { throw TemplateException(it) }
        val document = store.register(file.bytes, file.name, Document.Kind.TEMPLATE, contentType = contract.kind.contentType).first
        switchOff(contract, language)
        val saved = repo.save(DocumentTemplate(kind = contract.code, language = language, name = file.name, documentId = document.id, createdBy = userId))
        audit.record(userId, "template_uploaded", "document_template", saved.id, mapOf("kind" to contract.code, "language" to language))
        return saved
    }

    /** Back to the built-in layout. */
    @Transactional
    open fun remove(id: Long, userId: Long) {
        val template = repo.findById(id).orElseThrow { NoSuchElementException("Template $id not found") }
        repo.save(template.copy(active = false))
        audit.record(userId, "template_removed", "document_template", id)
    }

    private fun switchOff(contract: TemplateContract, language: String) {
        inUse().filter { it.kind == contract.code && it.language == language }.forEach { repo.saveAndFlush(it.copy(active = false)) }
    }

    private companion object { const val MAX_BYTES = 10_000_000 }
}
