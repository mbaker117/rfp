package com.rfp.service.catalog

import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.catalog.docling.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class CatalogAnchorServiceTest {

    private val docling = mockk<DoclingClient>()
    private val productRepo = mockk<ProductRepository>()
    private val attrDefRepo = mockk<AttributeDefRepository>()
    private val attributeRepo = mockk<ProductAttributeRepository>()
    private val diffRepo = mockk<CatalogDiffRepository>()

    private val motor = ProductClass(id = 1, name = "AC Motor")
    private val rpm = AttributeDef(id = 10, productClass = motor, name = "nameplate_rpm", label = "RPM", datatype = "numeric", matchOp = "eq")
    private val frame = AttributeDef(id = 11, productClass = motor, name = "frame", label = "Frame", datatype = "text", matchOp = "eq")
    private val saved = mutableListOf<ProductAttribute>()
    private val diffs = mutableListOf<CatalogDiff>()
    private val log = mutableListOf<String>()
    private val sent = mutableListOf<Int>()

    private fun product(id: Long, item: String, rpm: Int) = Product(id = id, supplier = Supplier(id = 1, name = "S"),
        productClass = motor, name = "Motor $item", source = "upload",
        attributes = """{"item_no":"$item","nameplate_rpm":$rpm,"frame":"56C"}""")

    private fun pdf(vararg pages: String): ByteArray = PDDocument().use { doc ->
        pages.forEach { text ->
            val page = PDPage().also { doc.addPage(it) }
            PDPageContentStream(doc, page).use {
                it.beginText(); it.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 10f); it.newLineAtOffset(50f, 700f)
                it.showText(text); it.endText()
            }
        }
        ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
    }

    private fun table(page: Int, item: String, rpm: String): ParsedTable {
        fun cell(row: Int, col: Int, text: String) = TableCell(row, col, text, row == 0, bbox = listOf(col * 50.0, 10.0, col * 50.0 + 40, 20.0))
        return ParsedTable("t0", page, 2, 2, listOf(cell(0, 0, "Nameplate RPM"), cell(0, 1, "Item No."), cell(1, 0, rpm), cell(1, 1, item)))
    }

    private fun service() = CatalogAnchorService(docling, productRepo, attrDefRepo, attributeRepo, diffRepo, pagesPerCall = 1)

    @BeforeEach
    fun setUp() {
        every { docling.configured } returns true
        every { attrDefRepo.findByProductClassId(1) } returns listOf(rpm, frame)
        every { attributeRepo.findByProductIdIn(any()) } returns emptyList()
        every { attributeRepo.saveAll(any<Iterable<ProductAttribute>>()) } answers { firstArg<Iterable<ProductAttribute>>().toList().also { saved += it } }
        every { diffRepo.saveAll(any<Iterable<CatalogDiff>>()) } answers { firstArg<Iterable<CatalogDiff>>().toList().also { diffs += it } }
        every { productRepo.findAllById(any()) } returns listOf(product(1, "5K100", 1725), product(2, "5K200", 1140))
    }

    private fun publish(created: Set<Long> = emptySet(), vararg pages: String = arrayOf("contents", "item 5K100", "item 5K200")) =
        service().publish(CatalogAnchorService.Source(pdf(*pages), 9, 7), mapOf(1L to 1..3, 2L to 1..3), created) { log += it }

    @Test
    fun `a value is anchored to its cell on the page of the catalog, not of the file sent to Docling`() {
        every { docling.convert(any(), any(), any()) } answers {
            sent += Loader.loadPDF(firstArg<ByteArray>()).use { it.numberOfPages }
            // Every file sent has one page, so Docling always says page 1.
            DoclingResult(listOf(if (sent.size == 1) table(1, "5K100", "1,725") else table(1, "5K200", "1,140")), "", 1)
        }

        val summary = publish()

        assertThat(sent).describedAs("the contents page holds no product, so it is never sent").containsExactly(1, 1)
        assertThat(summary.cellAnchored).isEqualTo(2)
        val anchored = saved.single { it.productId == 2L && it.attrDefId == rpm.id }
        assertThat(anchored.sourceAnchor).contains("\"page\":3").contains("p3-t0").contains("bbox")
        assertThat(anchored.sourceSpan).isEqualTo("1,140")
        assertThat(anchored.sourceDocumentId).isEqualTo(9)
        assertThat(anchored.provenance).isEqualTo(Provenance.LLM_PARSE)
        // The frame is not in the table, so it is anchored to the page and is less certain.
        val onPage = saved.single { it.productId == 2L && it.attrDefId == frame.id }
        assertThat(onPage.sourceAnchor).isEqualTo("""{"page":3}""")
        assertThat(onPage.confidence).isLessThan(anchored.confidence)
    }

    @Test
    fun `without Docling every value is still anchored to its page`() {
        every { docling.configured } returns false

        assertThat(publish().cellAnchored).isZero()
        assertThat(saved).hasSize(4).allMatch { it.anchored }
        verify(exactly = 0) { docling.convert(any(), any(), any()) }
    }

    @Test
    fun `a Docling outage is given up on, and the import keeps its page anchors`() {
        every { docling.convert(any(), any(), any()) } returns DoclingResult(emptyList(), "", 0, "connection refused")
        val products = (1L..5L).map { product(it, "5K10$it", 1725) }
        every { productRepo.findAllById(any()) } returns products

        service().publish(CatalogAnchorService.Source(pdf(*(1..5).map { "item 5K10$it" }.toTypedArray()), 9, 7),
            products.associate { it.id to it.id.toInt()..it.id.toInt() }) { log += it }

        verify(exactly = 3) { docling.convert(any(), any(), any()) }
        assertThat(saved).hasSize(10)
        assertThat(log).anyMatch { "connection refused" in it }
    }

    @Test
    fun `filling in products that already existed raises no review items, a new product raises one`() {
        every { docling.configured } returns false
        publish(created = setOf(2L))
        assertThat(diffs.map { it.productId to it.change }).containsExactly(2L to CatalogDiff.Change.NEW)
    }

    @Test
    fun `a value a person verified is kept`() {
        every { docling.configured } returns false
        every { attributeRepo.findByProductIdIn(any()) } returns listOf(ProductAttribute(id = 50, productId = 1,
            attrDefId = rpm.id, valueNum = java.math.BigDecimal(1750), provenance = Provenance.HUMAN))

        publish()

        assertThat(saved).noneMatch { it.productId == 1L && it.attrDefId == rpm.id }
        assertThat(diffs).anyMatch { it.change == CatalogDiff.Change.CONFLICT_WITH_VERIFIED && it.field == "nameplate_rpm" }
    }

    @Test
    fun `a page the accurate model cannot structure is read again with the fast one`() {
        every { docling.convert(any(), any(), DoclingClient.TableMode.ACCURATE) } returns
            DoclingResult(emptyList(), "", 1, unstructuredPages = setOf(1))
        every { docling.convert(any(), any(), DoclingClient.TableMode.FAST) } returnsMany listOf(
            DoclingResult(listOf(table(1, "5K100", "1,725")), "", 1),
            DoclingResult(emptyList(), "", 1, unstructuredPages = setOf(1)))

        assertThat(publish().cellAnchored).isEqualTo(1)
        assertThat(saved.first { it.sourceAnchor!!.contains("bbox") }.sourceAnchor).contains("\"page\":2")
        assertThat(log).anyMatch { "could not structure the tables on 1 page(s)" in it }
    }
}
