package com.rfp.service.documents

import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.AuditLog
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.tender.ReviewConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** The files a revision consists of. */
enum class DocumentKind(val file: String, val contentType: String) {
    LETTER("cover-letter.docx", DOCX),
    QUOTE("quote.xlsx", XLSX), MATRIX_XLSX("compliance-matrix.xlsx", XLSX), MATRIX_DOCX("compliance-matrix.docx", DOCX),
    PACK("submittal-pack.pdf", "application/pdf"), TRAIL("source-trail.json", "application/json");

    val code: String get() = name.lowercase()

    companion object { fun of(code: String): DocumentKind = entries.firstOrNull { it.code == code } ?: throw NoSuchElementException("There is no document '$code'") }
}
private const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
private const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

data class SetupBody(
    val projectName: String? = null, val projectRef: String? = null, val bidder: String? = null, val signatory: String? = null,
    val language: String = "en", val digits: String = "latin", val catalogPages: Boolean = false,
)

data class RevisionDto(val id: Long, val revision: Int, val draft: Boolean, val createdAt: Instant, val files: List<String>)

/** An offered product and the pages that will show it. */
data class SheetDto(val productId: Long, val lines: List<String>, val name: String, val mpn: String?, val sheets: List<CutSheet>, /** Attached for this tender, not shared by an admin. */ val own: Boolean)

/** [source]: who wrote it, `model`, `standard` or `human`. [current]: false when what it speaks of has changed. */
data class LetterDto(val body: String, val source: String, val approved: Boolean, val current: Boolean)

data class LetterBody(val body: String, val approve: Boolean = false)

/** [upToDate]: the latest revision says what would be said now. */
data class DocumentsDto(val setup: SetupBody, val letter: LetterDto?, val blockers: List<Blocker>, val lineCount: Int, val products: List<SheetDto>, val revisions: List<RevisionDto>, val upToDate: Boolean)

data class DocumentFile(val name: String, val contentType: String, val bytes: ByteArray)

/** Prepares a tender's documents and keeps every revision (§7). */
@Service
open class DocumentService(
    private val assembler: DossierAssembler,
    private val setupRepo: DocumentSetupRepository,
    private val revisionRepo: DocumentRevisionRepository,
    private val fileRepo: DocumentRevisionFileRepository,
    private val tenderRepo: TenderRepository,
    private val store: DocumentStore,
    private val sheetRepo: ProductDatasheetRepository,
    private val letterRepo: DocumentLetterRepository,
    private val writer: LetterWriter,
    private val audit: AuditLog,
) {
    internal var clock: Clock = Clock.systemUTC()

    @Transactional
    open fun overview(tender: Tender): DocumentsDto {
        val setup = setup(tender)
        val dossier = if (tender.status == DONE) assembler.submission(tender, setup) else null
        val revisions = revisionRepo.findByTenderIdOrderByRevisionDesc(tender.id)
        val files = fileRepo.findByRevisionIdIn(revisions.map { it.id }).groupBy { it.revisionId }
        val attachedHere = sheetRepo.findByTenderId(tender.id).map { it.productId }.toSet()
        return DocumentsDto(
            setup.run { SetupBody(projectName, projectRef, bidder, signatory, language, digits, catalogPages) },
            letterRepo.findById(tender.id).orElse(null)?.let { LetterDto(it.body, it.source, it.approvedAt != null, dossier?.letter?.current ?: false) }, dossier?.blockers().orEmpty(), dossier?.lines?.size ?: 0,
            dossier?.lines.orEmpty().filter { it.product != null }.groupBy { it.product!!.id }.values.map { own -> own[0].run { SheetDto(product!!.id, own.map { it.lineNo }, product.name, product.mpn, sheets, product.id in attachedHere) } },
            revisions.map { dto(it, files[it.id].orEmpty()) },
            upToDate = dossier != null && revisions.firstOrNull()?.inputHash == dossier.hash(),
        )
    }

    @Transactional
    open fun saveSetup(tender: Tender, body: SetupBody) {
        require(body.language in setOf("en", "ar")) { "The documents can be in 'en' or 'ar'" }
        require(body.digits in setOf("latin", "arabic")) { "Digits can be 'latin' or 'arabic'" }
        fun clean(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() }?.also { require(it.length <= MAX_TEXT && it.none(Char::isISOControl)) { "Use at most $MAX_TEXT characters on one line" } }
        setupRepo.save(DocumentSetup(tender.id, tender.tenantId, clean(body.projectName), clean(body.projectRef), clean(body.bidder), clean(body.signatory), body.language, body.digits, body.catalogPages, clock.instant()))
    }

    /** Writes the letter anew and leaves it unapproved. Not one transaction: a model may take its time. */
    open fun draftLetter(tender: Tender, userId: Long) {
        if (tender.status != DONE) throw ReviewConflictException("This tender is still being processed")
        val facts = LetterFacts.of(assembler.assemble(tender, setup(tender)))
        val (body, source) = writer.draft(tender, facts)
        letterRepo.save(DocumentLetter(tender.id, tender.tenantId, body, facts.language, source, facts.hash(), updatedAt = clock.instant()))
        audit.record(userId, "letter_drafted", "tender", tender.id, mapOf("source" to source))
    }

    /** What a person wrote, or the draft as it is when they changed nothing. Approving covers these words and today's facts. */
    @Transactional
    open fun saveLetter(tender: Tender, request: LetterBody, userId: Long) {
        if (tender.status != DONE) throw ReviewConflictException("This tender is still being processed")
        val body = request.body.replace("\r\n", "\n").trim()
        require(body.isNotEmpty() && body.length <= LetterWriter.MAX_LENGTH) { "A letter has 1 to ${LetterWriter.MAX_LENGTH} characters" }
        require(body.none { it.isISOControl() && it != '\n' && it != '\t' }) { "The letter contains characters that cannot be printed" }
        val before = letterRepo.findById(tender.id).orElse(null)
        val facts = LetterFacts.of(assembler.assemble(tender, setup(tender)))
        letterRepo.save(DocumentLetter(tender.id, tender.tenantId, body, facts.language, if (before?.body == body) before.source else "human", facts.hash(),
            approvedBy = userId.takeIf { request.approve }, approvedAt = clock.instant().takeIf { request.approve }, updatedAt = clock.instant()))
        audit.record(userId, if (request.approve) "letter_approved" else "letter_saved", "tender", tender.id)
    }

    /** Makes the next revision, or returns the last one when nothing it says would change. */
    @Transactional
    open fun prepare(tender: Tender, userId: Long): RevisionDto {
        if (tender.status != DONE) throw ReviewConflictException("This tender is still being processed")
        // Two clicks at once would otherwise both make revision 3.
        tenderRepo.lock(tender.id)
        val dossier = assembler.submission(tender, setup(tender))
        val hash = dossier.hash()
        val last = revisionRepo.findByTenderIdOrderByRevisionDesc(tender.id).firstOrNull()
        if (last?.inputHash == hash) return dto(last, fileRepo.findByRevisionIdIn(listOf(last.id)))

        val issue = Issue((last?.revision ?: 0) + 1, LocalDate.now(clock), dossier.blockers().isNotEmpty(), hash)
        val snapshot = Snapshot(dossier, issue).toJson()
        // Made from what is stored and not from what is in memory, so that the stored snapshot is known to be enough.
        val files = render(Snapshot.parse(snapshot))
        val revision = revisionRepo.save(DocumentRevision(tenderId = tender.id, revision = issue.revision, draft = issue.draft, inputHash = hash, snapshot = snapshot, createdBy = userId))
        val saved = files.map { (kind, bytes) ->
            fileRepo.save(DocumentRevisionFile(revision.id, kind.code, store.register(bytes, kind.file, Document.Kind.OUTPUT, contentType = kind.contentType).first.id))
        }
        audit.record(userId, "documents_prepared", "tender", tender.id, mapOf("revision" to issue.revision, "draft" to issue.draft, "inputHash" to hash))
        return dto(revision, saved)
    }

    /** The files of a revision as they were made then, whatever the programme would make of it today. */
    @Transactional(readOnly = true)
    open fun file(tender: Tender, revision: Int, kind: DocumentKind): DocumentFile {
        val found = revisionRepo.findByTenderIdOrderByRevisionDesc(tender.id).firstOrNull { it.revision == revision } ?: throw NoSuchElementException("There is no revision $revision")
        val file = fileRepo.findByRevisionIdIn(listOf(found.id)).firstOrNull { it.kind == kind.code } ?: throw NoSuchElementException("Revision $revision has no ${kind.file}")
        val bytes = store.bytesOf(file.documentId) ?: throw NoSuchElementException("The file is missing from the document store")
        return DocumentFile(kind.file.replaceFirst(".", "-tender-${tender.id}-rev-$revision${if (found.draft) "-DRAFT" else ""}."), kind.contentType, bytes)
    }

    /** The quote as of now, also for one proposal variant. It is a working paper, so it makes no revision. */
    @Transactional
    open fun quote(tender: Tender, chosen: Map<Long, Long?>? = null): ByteArray = working(tender, chosen).let { (dossier, issue) -> QuoteWorkbook.render(dossier, issue) }

    private fun working(tender: Tender, chosen: Map<Long, Long?>?): Snapshot {
        val dossier = assembler.assemble(tender, setup(tender), chosen)
        val last = revisionRepo.findByTenderIdOrderByRevisionDesc(tender.id).firstOrNull()?.revision ?: 0
        return Snapshot(dossier, Issue(last, LocalDate.now(clock), dossier.blockers().isNotEmpty(), dossier.hash()))
    }

    /** The products on offer now, for attaching data sheets. */
    @Transactional
    open fun offered(tender: Tender): List<DossierProduct> = assembler.assemble(tender, setup(tender)).lines.mapNotNull { it.product }.distinctBy { it.id }

    /** What is offered and what is open, without data sheets. */
    @Transactional
    open fun report(tender: Tender, chosen: Map<Long, Long?>? = null): ByteArray = working(tender, chosen).let { (dossier, issue) -> SubmittalPack.report(dossier, issue) }

    /** Ids of the stored files, for a tender that is about to go. */
    @Transactional(readOnly = true)
    open fun fileIds(tenderId: Long): List<Long> = fileRepo.findByRevisionIdIn(revisionRepo.findByTenderIdOrderByRevisionDesc(tenderId).map { it.id }).map { it.documentId }.plus(sheetRepo.findByTenderId(tenderId).map { it.documentId }).distinct()

    internal fun render(s: Snapshot): Map<DocumentKind, ByteArray> {
        val pack = SubmittalPack.render(s.dossier, s.issue, store::bytesOf)
        fun own(contract: TemplateContract, builtIn: (Dossier, Issue) -> ByteArray): Pair<DocumentKind, ByteArray> {
            val template = s.dossier.templates.firstOrNull { it.kind == contract.code } ?: return contract.kind to builtIn(s.dossier, s.issue)
            val bytes = store.bytesOf(template.documentId) ?: throw MissingSourceException("The template ${template.name} is missing from the document store")
            return contract.kind to Templates.fill(contract, bytes, s.dossier, s.issue)
        }
        return listOfNotNull(
            s.dossier.letter?.let { own(TemplateContract.LETTER, LetterDocument::docx) },
            own(TemplateContract.QUOTE, QuoteWorkbook::render),
            own(TemplateContract.MATRIX_XLSX, ComplianceMatrix::xlsx),
            own(TemplateContract.MATRIX_DOCX, ComplianceMatrix::docx),
            DocumentKind.PACK to pack.bytes,
            DocumentKind.TRAIL to SourceTrail.json(s.dossier, s.issue, pack.sheetPages),
        ).toMap()
    }

    /** What was saved, or a start: the bidder is the same company as last time. */
    private fun setup(tender: Tender): DocumentSetup = setupRepo.findById(tender.id).orElse(null)
        ?: setupRepo.findLatestOf(tender.userId).let { DocumentSetup(tender.id, tender.tenantId, bidder = it?.bidder, signatory = it?.signatory, language = it?.language ?: "en", digits = it?.digits ?: "latin", catalogPages = it?.catalogPages ?: false) }

    private fun dto(r: DocumentRevision, files: List<DocumentRevisionFile>) =
        RevisionDto(r.id, r.revision, r.draft, r.createdAt, DocumentKind.entries.map { it.code }.filter { code -> files.any { it.kind == code } })

    private companion object {
        const val DONE = "done"
        const val MAX_TEXT = 200
    }
}
