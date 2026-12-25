package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.domain.AttributeDef
import com.rfp.domain.Product
import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import com.rfp.repository.AttributeDefRepository
import com.rfp.repository.CatalogDiffRepository
import com.rfp.repository.ProductAttributeRepository
import com.rfp.repository.ProductRepository
import com.rfp.service.SpecNumbers
import com.rfp.service.catalog.docling.DoclingClient
import com.rfp.service.catalog.docling.ParsedTable
import com.rfp.service.catalog.docling.TableCellLocator
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream
import java.math.BigDecimal

/**
 * Publishes an import's specs to `product_attribute` with the place on the page each was read from (§4.2 A3
 * anchors, A8 publish, rule 4).
 *
 * Runs after the products are saved. Docling needs a minute or more per dense page on a CPU, and a person
 * waiting for a catalog to appear should not wait for its evidence as well. It is also why only pages that hold a
 * product are converted, in small windows cut out of the file, instead of the whole catalog.
 *
 * Each value gets the best anchor available: the table cell that states it, or else the page its product is
 * printed on. The second is what every value gets when Docling is not configured, is down, or could not structure
 * the table; those imports lose precision, not traceability.
 */
@Service
open class CatalogAnchorService(
    private val docling: DoclingClient,
    private val productRepo: ProductRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val attributeRepo: ProductAttributeRepository,
    private val diffRepo: CatalogDiffRepository,
    @Value("\${rfp.docling.pages-per-call:1}") private val pagesPerCall: Int = 1,
) {
    private val slf4j = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val publisher = CatalogPublisher()

    /** The file an import read. */
    data class Source(val bytes: ByteArray, val documentId: Long?, val ingestId: Long)

    data class Summary(val products: Int, val values: Int, val cellAnchored: Int)

    /**
     * @param pagesByProduct the pages (1-based) each saved product was extracted from
     * @param created products this run added; the rest already existed
     */
    open fun publish(
        source: Source,
        pagesByProduct: Map<Long, IntRange>,
        created: Set<Long> = emptySet(),
        log: (String) -> Unit = {},
    ): Summary {
        if (pagesByProduct.isEmpty()) return Summary(0, 0, 0)
        return Loader.loadPDF(source.bytes).use { pdf ->
            val products = pagesByProduct.keys.chunked(LOOKUP_BATCH).flatMap { productRepo.findAllById(it) }
            val pageText = PageText(pdf)
            val byPage = products.groupBy { pageOf(it, pagesByProduct.getValue(it.id), pageText) }.toSortedMap()
            val windows = byPage.keys.chunked(pagesPerCall.coerceAtLeast(1))

            if (docling.configured) log("Reading table cells for source anchors: ${byPage.size} page(s)")
            else log("Docling is not configured (rfp.docling.base-url), so values are anchored to pages, not cells")

            var values = 0
            var cellAnchored = 0
            var unstructured = 0
            var failures = 0
            val defsByClass = mutableMapOf<Long, List<AttributeDef>>()
            for (pages in windows) {
                var tables = emptyList<ParsedTable>()
                if (docling.configured && failures < MAX_CONSECUTIVE_FAILURES) {
                    val result = docling.convert(slice(pdf, pages), "pages-${pages.first()}-${pages.last()}.pdf")
                    if (result.ok) {
                        failures = 0
                        tables = result.tables.mapNotNull { inCatalog(it, pages) }
                        for (page in result.unstructuredPages.mapNotNull { pages.getOrNull(it - 1) }) {
                            // The accurate model gave up on this page's table; the fast one often does not.
                            val retry = docling.convert(slice(pdf, listOf(page)), "page-$page.pdf", DoclingClient.TableMode.FAST)
                            if (retry.tables.isEmpty()) unstructured++
                            else tables = tables.filter { it.page != page } + retry.tables.mapNotNull { inCatalog(it, listOf(page)) }
                        }
                    } else {
                        failures++
                        log("No table cells for page(s) ${pages.joinToString(", ")}: ${result.error}")
                        if (failures == MAX_CONSECUTIVE_FAILURES) log("Docling keeps failing; the remaining values are anchored to pages")
                    }
                }
                for (page in pages) {
                    val locator = TableCellLocator(tables.filter { it.page == page })
                    val (written, cells) = publishPage(byPage.getValue(page), page, locator, source, created, defsByClass)
                    values += written
                    cellAnchored += cells
                }
            }
            if (unstructured > 0) log("Docling could not structure the tables on $unstructured page(s); their values are anchored to the page")
            log("Source anchors: $values value(s) on ${products.size} product(s), $cellAnchored to a table cell")
            Summary(products.size, values, cellAnchored)
        }
    }

    /**
     * The same for a spreadsheet: a value is anchored to its cell, or to the row that names its product. A product no
     * row names gets no anchor, because "somewhere in this file" is not a place anybody can check.
     */
    open fun publishSheet(source: Source, productIds: Set<Long>, created: Set<Long> = emptySet(), log: (String) -> Unit = {}): Summary {
        if (productIds.isEmpty()) return Summary(0, 0, 0)
        val rows = SheetRows.of(source.bytes)
        val products = productIds.chunked(LOOKUP_BATCH).flatMap { productRepo.findAllById(it) }
        val places = products.mapNotNull { p -> attributesOf(p).let { specs -> rows.find(identifiersOf(p, specs), specs.values) }?.let { p.id to it } }.toMap()
        val defsByClass = mutableMapOf<Long, List<AttributeDef>>()
        var values = 0
        var cells = 0
        products.filter { it.id in places }.chunked(LOOKUP_BATCH).forEach { batch ->
            val (written, exact) = publishAll(batch, source, created, defsByClass) { product -> { _, value -> places.getValue(product.id).placeOf(value) } }
            values += written
            cells += exact
        }
        if (places.size < products.size) log("${products.size - places.size} product(s) are in no row under their own number; their values have no source anchor")
        log("Source anchors: $values value(s) on ${places.size} product(s), $cells to a cell")
        return Summary(places.size, values, cells)
    }

    /** Where a value stands: the anchor, the words there, and whether it is the value itself or only its surroundings. */
    internal data class Place(val anchor: String, val span: String?, val exact: Boolean)

    private fun publishPage(
        products: List<Product>, page: Int, locator: TableCellLocator, source: Source,
        created: Set<Long>, defsByClass: MutableMap<Long, List<AttributeDef>>,
    ): Pair<Int, Int> = publishAll(products, source, created, defsByClass) { product ->
        val row = identifiersOf(product, attributesOf(product)).firstNotNullOfOrNull { locator.rowOf(it) }
        val place: (String, Any) -> Place = { name, value ->
            row?.let { locator.cellOf(it, name, value) }?.let { Place(it.toJson(), it.cell.text, exact = true) } ?: Place("""{"page":$page}""", null, exact = false)
        }
        place
    }

    private fun publishAll(
        products: List<Product>, source: Source, created: Set<Long>, defsByClass: MutableMap<Long, List<AttributeDef>>,
        places: (Product) -> (String, Any) -> Place,
    ): Pair<Int, Int> {
        val existing = attributeRepo.findByProductIdIn(products.map { it.id }).groupBy { it.productId }
        var cells = 0
        var values = 0
        val outcomes = products.map { product ->
            val defs = product.productClass?.id?.let { id -> defsByClass.getOrPut(id) { attrDefRepo.findByProductClassId(id) } }.orEmpty()
            val candidates = candidates(product, defs, places(product), source.documentId)
            values += candidates.size
            cells += candidates.count { it.second }
            val current = existing[product.id].orEmpty()
            val outcome = publisher.publish(
                productId = product.id,
                existing = current,
                candidates = candidates.map { it.first },
                ingestId = source.ingestId,
                attributeNames = defs.associate { it.id to it.name },
                isNewProduct = current.isEmpty(),
            )
            // A product that existed before its specs had rows is being filled in, not discovered. Without this the
            // first import after this change would put the whole catalog in the review queue as new.
            if (current.isEmpty() && product.id !in created) outcome.copy(diffs = emptyList()) else outcome
        }
        attributeRepo.saveAll(outcomes.flatMap { it.toWrite })
        diffRepo.saveAll(outcomes.flatMap { it.diffs })
        return values to cells
    }

    /** One candidate per spec that has a definition, with whether it is anchored to a cell. */
    private fun candidates(
        product: Product, defs: List<AttributeDef>, place: (String, Any) -> Place, documentId: Long?,
    ): List<Pair<ProductAttribute, Boolean>> {
        val attributes = attributesOf(product)
        return defs.mapNotNull { def ->
            val value = attributes[def.name] ?: return@mapNotNull null
            val found = place(def.name, value)
            val number = if (def.datatype == "numeric") SpecNumbers.parse(value)?.let { BigDecimal.valueOf(it) } else null
            val bool = if (number == null) value as? Boolean else null
            val text = if (number == null && bool == null) value.toString().takeIf { it.isNotBlank() } ?: return@mapNotNull null else null
            ProductAttribute(
                productId = product.id,
                attrDefId = def.id,
                valueNum = number,
                valueText = text,
                valueBool = bool,
                unit = def.canonicalUnit.takeIf { number != null },
                valueCanonical = number,    // the import has already converted it to the canonical unit
                provenance = Provenance.LLM_PARSE,
                confidence = if (found.exact) CONFIDENCE_IN_CELL else CONFIDENCE_ON_PAGE,
                sourceDocumentId = documentId,
                sourceAnchor = found.anchor,
                sourceSpan = found.span,
            ) to found.exact
        }
    }

    private fun attributesOf(product: Product): Map<String, Any> =
        runCatching { mapper.readValue<Map<String, Any?>>(product.attributes) }.getOrDefault(emptyMap())
            .mapNotNull { (key, value) -> value?.let { key to it } }.toMap()

    /** Most specific first, in the order the import itself identifies a product. */
    private fun identifiersOf(product: Product, attributes: Map<String, Any>) =
        listOfNotNull(attributes["item_no"]?.toString(), product.mpn).map { it.trim() }.filter { it.isNotEmpty() }

    /** The page printing the product's number, or the first page of its chunk when no page prints it. */
    private fun pageOf(product: Product, pages: IntRange, text: PageText): Int {
        if (pages.first == pages.last) return pages.first
        return identifiersOf(product, attributesOf(product)).firstNotNullOfOrNull { id ->
            pages.firstOrNull { text.prints(it, id) }
        } ?: pages.first
    }

    private class PageText(private val pdf: PDDocument) {
        private val stripper = PDFTextStripper()
        private val cache = mutableMapOf<Int, String>()

        fun prints(page: Int, identifier: String): Boolean {
            val text = cache.getOrPut(page) {
                stripper.startPage = page
                stripper.endPage = page
                stripper.getText(pdf)
            }
            return Regex("(?<![\\w-])" + Regex.escape(identifier) + "(?![\\w-])", RegexOption.IGNORE_CASE).containsMatchIn(text)
        }
    }

    /** Only [pages], as a file of their own: the source can be hundreds of megabytes and is sent per window. */
    private fun slice(pdf: PDDocument, pages: List<Int>): ByteArray = PDDocument().use { part ->
        pages.forEach { part.importPage(pdf.getPage(it - 1)) }
        ByteArrayOutputStream().also { part.save(it) }.toByteArray()
    }

    /** Puts a table of a sliced file back on its page in the catalog, with an id that is unique across windows. */
    private fun inCatalog(table: ParsedTable, pages: List<Int>): ParsedTable? {
        val page = pages.getOrNull(table.page - 1) ?: run {
            slf4j.warn("Docling reported a table on page {} of a {}-page file; ignoring it", table.page, pages.size)
            return null
        }
        return table.copy(page = page, tableId = "p$page-${table.tableId}")
    }

    private companion object {
        const val LOOKUP_BATCH = 500
        const val MAX_CONSECUTIVE_FAILURES = 3
        /**
         * Placeholders until confidence is calibrated (P4.2). The order is what carries information: a value found
         * in the product's own row is better supported than one known only to come from the page.
         */
        const val CONFIDENCE_IN_CELL = 0.9f
        const val CONFIDENCE_ON_PAGE = 0.6f
    }
}
