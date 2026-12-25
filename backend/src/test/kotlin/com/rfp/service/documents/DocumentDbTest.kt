package com.rfp.service.documents

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.AuditLog
import com.rfp.service.MatchingEngineService
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.matching.Answer
import com.rfp.service.matching.AttributeResult
import com.rfp.service.matching.ComplianceVerdict
import com.rfp.service.tender.ReviewConflictException
import io.mockk.every
import io.mockk.mockk
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** From the tables to a revision and back, on a real Postgres. Rolled back. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class DocumentDbTest(
    @Autowired val users: AppUserRepository, @Autowired val tenders: TenderRepository, @Autowired val lines: TenderLineRepository, @Autowired val suppliers: SupplierRepository,
    @Autowired val products: ProductRepository, @Autowired val classes: ProductClassRepository, @Autowired val defs: AttributeDefRepository, @Autowired val attributes: ProductAttributeRepository,
    @Autowired val results: MatchResultRepository, @Autowired val decisions: MatchDecisionRepository, @Autowired val documents: DocumentRepository, @Autowired val setups: DocumentSetupRepository,
    @Autowired val revisions: DocumentRevisionRepository, @Autowired val files: DocumentRevisionFileRepository, @Autowired val audit: AuditEventRepository, @Autowired val sheets: ProductDatasheetRepository, @Autowired val letters: DocumentLetterRepository, @Autowired val templates: DocumentTemplateRepository,
    @Autowired val em: EntityManager, @Autowired val jdbc: JdbcTemplate,
) {
    @TempDir lateinit var dir: Path
    private val json = ObjectMapper()
    private val matching = mockk<MatchingEngineService>()
    private val store by lazy { DocumentStore(documents, dir.toString()) }
    private val service by lazy { DocumentService(DossierAssembler(lines, results, decisions, products, attributes, defs, documents, matching, sheets, letters, templates), setups, revisions, files, tenders, store, sheets, letters, LetterWriter(llm), AuditLog(audit)) }
    private val llm = mockk<com.rfp.service.LlmService> {
        every { withTender(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
        every { draftCoverLetter(any(), any()) } throws com.rfp.service.LlmException("no model")
    }

    private val templateService by lazy { TemplateService(templates, store, AuditLog(audit)) }

    private fun approve() { service.saveLetter(tender, LetterBody("We submit our offer.", approve = true), user.id); em.flush() }
    private val datasheets by lazy { DatasheetService(sheets, store, AuditLog(audit)) }
    private lateinit var tender: Tender
    private lateinit var user: AppUser
    private lateinit var supplier: Supplier
    private lateinit var mccb: ProductClass
    private lateinit var poles: AttributeDef
    private lateinit var catalog: Document

    @BeforeEach
    fun setUp() {
        val tag = UUID.randomUUID().toString().take(8)
        user = users.save(AppUser(username = "u-$tag", passwordHash = "x"))
        supplier = suppliers.save(Supplier(name = "S-$tag"))
        mccb = classes.save(ProductClass(name = "MCCB-$tag"))
        poles = defs.save(AttributeDef(productClass = mccb, name = "poles", label = "Number of poles", datatype = "numeric", matchOp = "eq"))
        catalog = store.register("catalog $tag".toByteArray(), "catalog.pdf", Document.Kind.CATALOG).first
        val boq = store.register("boq $tag".toByteArray(), "boq.xlsx", Document.Kind.TENDER).first
        tender = tenders.save(Tender(userId = user.id, filename = "boq.xlsx", fileType = "xlsx", status = "done", documentId = boq.id, clientRef = "Ministry"))
        service.clock = Clock.fixed(Instant.parse("2027-01-05T10:00:00Z"), ZoneOffset.UTC)
        service.saveSetup(tender, SetupBody("Hospital", "T-1", "Acme Trading", "R. Salem"))
    }

    private fun product(name: String, traced: Boolean = true): Product {
        val p = products.save(Product(supplier = supplier, productClass = mccb, name = name, mpn = "M-$name", source = "upload", attributes = """{"poles":4,"brand":"Schneider"}"""))
        attributes.save(ProductAttribute(productId = p.id, attrDefId = poles.id, valueNum = BigDecimal(4), provenance = Provenance.LLM_PARSE, confidence = 0.9f, sourceDocumentId = catalog.id, sourceAnchor = """{"page":12}""".takeIf { traced }))
        return p
    }

    private fun answer(offered: String? = "4") = AttributeResult("poles", ">=4", offered, if (offered == null) Answer.UNVERIFIABLE else Answer.COMPLIANT)

    private fun line(no: String, suggested: Product?, decided: Product? = suggested, outcome: String? = "product", position: Int = no.toInt()): TenderLine {
        val line = lines.save(TenderLine(tender = tender, lineNo = no, rawText = "raw $no", description = "breaker $no", qty = BigDecimal("3.000"), qtyUnit = "nos", position = position, sourceAnchor = """{"sheet":"BOQ","cell":"A$no"}"""))
        results.save(MatchResult(line = line, product = suggested, status = if (suggested == null) "not_found" else "matched", reason = "brand_not_carried".takeIf { suggested == null },
            attributeVerdicts = json.writeValueAsString(listOf(answer())), engineVersion = "m4-1.0", lineVerdict = "COMPLIANT",
            alternatives = """[{"productId":1,"name":"Other","mpn":null,"lineVerdict":"DEVIATION","price":99.5}]"""))
        outcome?.let { decisions.save(MatchDecision(lineId = line.id, outcome = it, productId = decided?.id, userId = user.id)) }
        em.flush()
        return line
    }

    private fun dossier(revision: Int) = Snapshot.parse(revisions.findByTenderIdOrderByRevisionDesc(tender.id).first { it.revision == revision }.snapshot).dossier

    @Test
    fun `a revision says what people decided, where every value was read, and no price`() {
        val chosen = product("chosen")
        line("2", product("suggested"), chosen)
        line("1", product("agreed"))
        line("3", null, outcome = "not_found")
        line("4", product("dear"), null, "no_bid")
        every { matching.check(any(), listOf(chosen.id)) } answers { mapOf(chosen.id to ComplianceVerdict(firstArg<TenderLine>().id, chosen.id, listOf(answer(null)))) }

        approve()
        val made = service.prepare(tender, user.id)

        assertThat(made.revision to made.draft).isEqualTo(1 to false)
        val d = dossier(1)
        assertThat(d.lines.map { it.lineNo to it.product?.name }).containsExactly("1" to "agreed", "2" to "chosen", "3" to null, "4" to null)
        assertThat(d.lines.map { it.outcome }).containsExactly(Outcome.PRODUCT, Outcome.PRODUCT, Outcome.NOT_FOUND, Outcome.NO_BID)
        assertThat(d.lines.map { it.verdict }).describedAs("another product is judged again").containsExactly(Answer.COMPLIANT, Answer.UNVERIFIABLE, null, null)
        val value = d.lines[0].results.single()
        assertThat(value.label to value.required).isEqualTo("Number of poles" to "≥ 4")
        assertThat(value.source).isEqualTo(ValueSource("llm_parse", SourcePlace(catalog.id, "catalog.pdf", catalog.fileHash, page = 12)))
        assertThat(d.lines[0].place).isEqualTo(SourcePlace(tender.documentId, "boq.xlsx", documents.findById(tender.documentId!!).get().fileHash, sheet = "BOQ", cell = "A1"))
        assertThat(d.lines[0].product!!.make).isEqualTo("Schneider")
        assertThat(revisions.findAll().first { it.id == made.id }.snapshot).doesNotContain("99.5").doesNotContain("price")
    }

    @Test
    fun `preparing twice makes one revision, a change makes the next, and an old one stays as it was`() {
        line("1", product("a"))
        val first = service.prepare(tender, user.id)
        service.clock = Clock.offset(service.clock, Duration.ofDays(3))
        assertThat(service.prepare(tender, user.id).id).describedAs("another day is not another content").isEqualTo(first.id)
        assertThat(service.overview(tender).upToDate).isTrue()
        val old = service.file(tender, 1, DocumentKind.QUOTE)

        service.saveSetup(tender, SetupBody("Hospital, phase 2", "T-1", "Acme Trading"))
        assertThat(service.overview(tender).upToDate).isFalse()
        assertThat(service.prepare(tender, user.id).revision).isEqualTo(2)
        assertThat(service.file(tender, 1, DocumentKind.QUOTE).bytes).isEqualTo(old.bytes)
        assertThat(old.name).isEqualTo("quote-tender-${tender.id}-rev-1-DRAFT.xlsx")
        assertThat(service.render(Snapshot.parse(revisions.findById(first.id).get().snapshot))[DocumentKind.QUOTE]).describedAs("and can be made again from its snapshot").isEqualTo(old.bytes)
        assertThat(service.overview(tender).revisions.map { it.revision }).containsExactly(2, 1)
        assertThatThrownBy { service.file(tender, 9, DocumentKind.QUOTE) }.isInstanceOf(NoSuchElementException::class.java)
    }

    @Test
    fun `it stays a draft while anything is open`() {
        line("1", product("a", traced = false))
        val undecided = line("2", product("b"), outcome = null)
        lines.save(undecided.copy(needsReview = true))
        products.save(line("3", product("c")).let { results.findByLineId(it.id)!!.product!!.copy(isStale = true) })
        em.flush(); em.clear()
        assertThat(service.overview(tender).blockers).containsExactly(Blocker("requirement_in_review", listOf("2")), Blocker("undecided", listOf("2")),
            Blocker("product_withdrawn", listOf("3")), Blocker("letter_missing"), Blocker("value_untraced", listOf("1")))
        assertThat(service.prepare(tender, user.id).draft).isTrue()
        assertThat(service.file(tender, 1, DocumentKind.MATRIX_DOCX).name).endsWith("-DRAFT.docx")
    }

    @Test
    fun `a value a person entered needs no page`() {
        val p = product("a")
        attributes.save(attributes.findByProductId(p.id).single().copy(provenance = Provenance.HUMAN, confidence = 1f, sourceAnchor = null, sourceDocumentId = null))
        line("1", p)
        approve()
        assertThat(service.prepare(tender, user.id).draft).isFalse()
        assertThat(dossier(1).lines.single().results.single().source).isEqualTo(ValueSource("human", null))
    }

    @Test
    fun `a tender in progress has no documents, and a new one starts with the last bidder`() {
        assertThatThrownBy { service.prepare(tender.copy(status = "matching"), user.id) }.isInstanceOf(ReviewConflictException::class.java)
        val next = tenders.save(Tender(userId = user.id, filename = "n", fileType = "pdf", status = "matching"))
        em.flush()
        assertThat(service.overview(next).setup).isEqualTo(SetupBody(bidder = "Acme Trading", signatory = "R. Salem"))
        assertThatThrownBy { service.saveSetup(next, SetupBody(language = "fr")) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { service.saveSetup(next, SetupBody(bidder = "a\nb")) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the files go with their tender and not before`() {
        line("1", product("a"))
        datasheets.attach(tender, offered("a"), pdf(1, "a.pdf"), null, false, user.id, false)
        em.flush()
        service.prepare(tender, user.id)
        em.flush()
        val ids = service.fileIds(tender.id)
        assertThat(ids).describedAs("every file, and the tender's own data sheet").hasSize(DocumentKind.entries.size)      // no letter, so one less, and the sheet
        ids.forEach(store::removeIfUnused)
        em.flush()
        assertThat(documents.findAllById(ids)).hasSize(ids.size)
        listOf("document_revision", "product_datasheet").forEach { jdbc.update("DELETE FROM $it WHERE tender_id = ?", tender.id) }
        em.clear()
        ids.forEach(store::removeIfUnused)
        em.flush()
        assertThat(documents.findAllById(ids)).isEmpty()
    }

    private fun pdf(pages: Int, name: String) = UploadedSheet(name, org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
        repeat(pages) { doc.addPage(org.apache.pdfbox.pdmodel.PDPage()) }
        doc.documentInformation.title = name + UUID.randomUUID()
        java.io.ByteArrayOutputStream().also(doc::save).toByteArray()
    })

    private fun offered(name: String) = service.offered(tender).single { it.name == name }
    private fun shown(name: String) = service.overview(tender).products.single { it.name == name }.sheets

    @Test
    fun `a data sheet serves its own tender, unless an admin gives it to all`() {
        line("1", product("alpha"))
        assertThatThrownBy { datasheets.attach(tender, offered("alpha"), pdf(1, "a.pdf"), null, shared = true, user.id, admin = false) }.isInstanceOf(IllegalArgumentException::class.java)
        datasheets.attach(tender, offered("alpha"), pdf(3, "all.pdf"), null, shared = true, user.id, admin = true)
        datasheets.attach(tender, offered("alpha"), pdf(9, "mine.pdf"), " 4 - 5 ", shared = false, user.id, admin = false)
        em.flush()
        assertThat(shown("alpha").single()).satisfies({ assertThat(listOf(it.file, it.from, it.to, it.kind)).containsExactly("mine.pdf", 4, 5, "datasheet") })

        val other = tenders.save(Tender(userId = user.id, filename = "o", fileType = "pdf", status = "done"))
        assertThat(sheets.findFor(listOf(offered("alpha").id), other.id).single().tenderId).describedAs("another tender sees the shared one only").isNull()

        datasheets.attach(tender, offered("alpha"), pdf(2, "newer.pdf"), "2", shared = false, user.id, admin = false)
        em.flush()
        assertThat(shown("alpha").single().file).describedAs("a second upload replaces the first").isEqualTo("newer.pdf")
        datasheets.detach(tender, offered("alpha").id, user.id)
        em.flush()
        assertThat(shown("alpha").single().file).isEqualTo("all.pdf")
        assertThat(service.overview(tender).products.single().own).isFalse()
        assertThatThrownBy { datasheets.detach(tender, offered("alpha").id, user.id) }.isInstanceOf(NoSuchElementException::class.java)
    }

    @Test
    fun `a file that cannot be a data sheet is refused with the reason`() {
        line("1", product("alpha"))
        val product = offered("alpha")
        fun refused(file: UploadedSheet, pages: String?, why: String) = assertThatThrownBy { datasheets.attach(tender, product, file, pages, false, user.id, false) }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(why)
        refused(UploadedSheet("x.pdf", "hello".toByteArray()), null, "not a PDF")
        refused(UploadedSheet("x.pdf", ByteArray(0)), null, "at most")
        refused(pdf(3, "x.pdf"), "2-7", "pages 1 to 3")
        refused(pdf(3, "x.pdf"), "3-2", "pages 1 to 3")
        refused(pdf(3, "x.pdf"), "all", "3 or 3-5")
        refused(pdf(30, "x.pdf"), null, "at most 20 pages")
    }

    @Test
    fun `files are given to the product whose number they carry, and never guessed`() {
        line("1", product("NSX100"))
        line("2", product("NSX100F"))
        val report = datasheets.attachByName(tender, service.offered(tender), listOf(pdf(1, "Datasheet m-nsx100f rev2.pdf"), pdf(1, "M_NSX100.pdf"), pdf(1, "brochure.pdf"), UploadedSheet("M-NSX100.pdf", "x".toByteArray())), user.id)
        assertThat(report.attached).isEqualTo(mapOf("Datasheet m-nsx100f rev2.pdf" to "NSX100F", "M_NSX100.pdf" to "NSX100"))
        assertThat(report.problems.keys).containsExactly("brochure.pdf", "M-NSX100.pdf")
    }

    @Test
    fun `a catalog page stands in only when that was asked for`() {
        line("1", product("alpha"))
        assertThat(shown("alpha")).isEmpty()
        service.saveSetup(tender, SetupBody("Hospital", bidder = "Acme", catalogPages = true))
        assertThat(shown("alpha").single()).isEqualTo(CutSheet(catalog.id, "catalog.pdf", catalog.fileHash, 12, 12, "catalog_page"))
        // The made-up catalog is not a PDF. Nothing is saved, rather than a pack with a page missing.
        assertThatThrownBy { service.prepare(tender, user.id) }.isInstanceOf(MissingSourceException::class.java)
        assertThat(revisions.findByTenderIdOrderByRevisionDesc(tender.id)).isEmpty()
    }

    @Test
    fun `an approval covers the words and what they were about, and no more`() {
        line("1", product("a"))
        fun state() = service.overview(tender).let { o -> o.letter!!.let { Triple(it.source, it.approved, it.current) } to o.blockers.map { it.code } }

        service.draftLetter(tender, user.id)
        em.flush()
        assertThat(state()).isEqualTo(Triple("standard", false, true) to listOf("letter_unapproved"))
        val draft = service.overview(tender).letter!!.body
        assertThat(draft).contains("Hospital", "The tender has 1 items, of which we offer 1.", "Schneider", "Every offered product meets")

        service.saveLetter(tender, LetterBody(draft, approve = true), user.id)
        assertThat(state()).describedAs("approving a draft does not make a person its writer").isEqualTo(Triple("standard", true, true) to emptyList<String>())
        val made = service.prepare(tender, user.id)
        assertThat(made.draft to made.files.first()).isEqualTo(false to "letter")

        line("2", null, outcome = "not_found")
        assertThat(state()).isEqualTo(Triple("standard", true, false) to listOf("letter_outdated"))
        service.saveLetter(tender, LetterBody("$draft\r\nP.S.", approve = false), user.id)
        assertThat(state()).isEqualTo(Triple("human", false, true) to listOf("letter_unapproved"))
        assertThatThrownBy { service.saveLetter(tender, LetterBody("  "), user.id) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { service.saveLetter(tender, LetterBody("a\u0007b"), user.id) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a working paper needs no letter`() {
        line("1", product("a"))
        val sheet = org.apache.poi.xssf.usermodel.XSSFWorkbook(service.quote(tender).inputStream()).getSheetAt(0)
        assertThat(sheet.map { it.getCell(0)?.toString().orEmpty() }).noneMatch { it.contains("DRAFT") || it.contains("letter") }
    }

    @Test
    fun `the company's own template is used in its language, and a revision remembers which`() {
        line("1", product("a"))
        approve()
        val before = service.prepare(tender, user.id)
        fun words(revision: Int) = org.apache.poi.xwpf.usermodel.XWPFDocument(service.file(tender, revision, DocumentKind.LETTER).bytes.inputStream()).use { doc -> doc.paragraphs.map { it.text } }
        assertThat(words(1)).contains("Yours faithfully,")

        fun template(text: String) = UploadedSheet("ours.docx", org.apache.poi.xwpf.usermodel.XWPFDocument().use { doc -> doc.createParagraph().createRun().setText(text); java.io.ByteArrayOutputStream().also(doc::write).toByteArray() })
        assertThatThrownBy { templateService.upload(TemplateContract.LETTER, "en", template("no placeholders"), user.id) }.isInstanceOf(TemplateException::class.java)
        templateService.upload(TemplateContract.LETTER, "ar", template("AR {{draft}}{{letter}}"), user.id)
        em.flush()
        assertThat(service.overview(tender).upToDate).describedAs("a template for the other language changes nothing").isTrue()

        val first = templateService.upload(TemplateContract.LETTER, "en", template("OURS {{draft}}{{letter}}"), user.id)
        val second = templateService.upload(TemplateContract.LETTER, "en", template("NEWER {{draft}}{{letter}}"), user.id)
        em.flush()
        assertThat(templateService.inUse().map { it.id }).contains(second.id).doesNotContain(first.id)
        assertThat(service.prepare(tender, user.id).revision).isEqualTo(before.revision + 1)
        assertThat(words(2)).containsExactly("NEWER We submit our offer.")
        assertThat(words(1)).contains("Yours faithfully,")

        templateService.remove(second.id, user.id)
        em.flush()
        assertThat(service.prepare(tender, user.id).revision).isEqualTo(3)
        assertThat(words(3)).isEqualTo(words(1).map { it })
    }
}
