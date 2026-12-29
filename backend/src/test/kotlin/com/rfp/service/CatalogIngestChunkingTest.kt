package com.rfp.service

import com.rfp.domain.*
import com.rfp.dto.*
import com.rfp.repository.*
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

class CatalogIngestChunkingTest {

    private val supplierRepo = mockk<SupplierRepository>()
    private val productClassRepo = mockk<ProductClassRepository>()
    private val attrDefRepo = mockk<AttributeDefRepository>()
    private val productRepo = mockk<ProductRepository>()
    private val productPriceRepo = mockk<ProductPriceRepository>()
    private val priceHistoryRepo = mockk<ProductPriceHistoryRepository>()
    private val ingestRepo = mockk<CatalogIngestRepository>()
    private val llmService = mockk<LlmService>().also {
        // runIngest tags the import for telemetry and the budget breaker; the tag is transparent to these tests.
        every { it.withIngest(any(), any<() -> Any>()) } answers { secondArg<() -> Any>().invoke() }
    }
    private val unitService = mockk<UnitNormalizationService>()
    private val docParser = mockk<DocumentParsingService>()

    private val supplier = Supplier(id = 1L, name = "Grainger")
    private val productClass = ProductClass(id = 10L, name = "Gas Detector")
    private val ingest = CatalogIngest(id = 7L, supplier = supplier, kind = "admin_upload")

    private val savedIngests = Collections.synchronizedList(mutableListOf<CatalogIngest>())
    private val savedProducts = Collections.synchronizedList(mutableListOf<Product>())
    private val existingProducts = mutableListOf<Product>()
    private val ids = AtomicLong(100)

    /** Four 40-char pages; with chunkChars=50 each page becomes its own chunk. */
    private val fourPages = (1..4).joinToString("\u000C") { "PAGE-$it ".padEnd(40, '.') }

    private val chunkCache = java.util.concurrent.ConcurrentHashMap<String, CatalogChunkCache>()
    private val chunkCacheRepo = mockk<CatalogChunkCacheRepository>()
    private val asked = mutableListOf<CatalogDiff>()
    private val diffRepo = mockk<CatalogDiffRepository> { every { saveAll(any<List<CatalogDiff>>()) } answers { firstArg<List<CatalogDiff>>().also { asked += it } } }

    private fun service(maxChunks: Int = 150, parallelism: Int = 2, chunkChars: Int = 50, model: String = "model-a") = CatalogIngestService(
        supplierRepo, productClassRepo, attrDefRepo, productRepo,
        productPriceRepo, priceHistoryRepo, ingestRepo, llmService, unitService, docParser,
        chunkChars = chunkChars, maxChunks = maxChunks, parallelism = parallelism,
        chunkCacheRepo = chunkCacheRepo, model = model, diffRepo = diffRepo
    )

    private fun productFor(chunk: String): List<ParsedProduct> {
        val page = Regex("PAGE-(\\d+)").find(chunk)!!.groupValues[1]
        return listOf(ParsedProduct("Gas Detector", "Detector $page", "GD-$page", null, "JOD", mapOf("range_ppm" to page.toDouble())))
    }

    /** One product per "ROW-n" line in the chunk. */
    private fun rowsIn(chunk: String): List<ParsedProduct> =
        Regex("ROW-(\\d+)").findAll(chunk).map { m ->
            val n = m.groupValues[1]
            ParsedProduct("Gas Detector", "Detector $n", "GD-$n", null, "JOD", emptyMap())
        }.toList()

    private fun ok(products: List<ParsedProduct>) = CatalogBatchResult(products, truncated = false)

    @BeforeEach
    fun setUp() {
        every { ingestRepo.save(any()) } answers { firstArg<CatalogIngest>().also { savedIngests.add(it) } }
        every { supplierRepo.save(any()) } answers { firstArg() }
        every { productClassRepo.findAll() } returns listOf(productClass)
        every { productClassRepo.findByNameIgnoreCase("Gas Detector") } returns productClass
        every { attrDefRepo.findByProductClassId(10L) } returns emptyList()
        every { unitService.normalizeAttributes(any(), any()) } answers { firstArg() }
        every { productRepo.findAllBySupplierIdAndItemNo(1L, any()) } returns emptyList()
        every { productRepo.findAllBySupplierIdAndMpnIgnoreCase(1L, any()) } returns emptyList()
        every { productRepo.findAllBySupplierIdAndNameIgnoreCase(1L, any()) } returns emptyList()
        every { productRepo.save(any()) } answers {
            val p = firstArg<Product>()
            (if (p.id == 0L) p.copy(id = ids.incrementAndGet()) else p).also { savedProducts.add(it) }
        }
        every { productRepo.findBySupplierId(1L) } answers { existingProducts.toList() }
        every { chunkCacheRepo.findByCacheKey(any()) } answers { chunkCache[firstArg()] }
        every { chunkCacheRepo.save(any()) } answers { firstArg<CatalogChunkCache>().also { chunkCache[it.cacheKey] = it } }
    }

    @Test
    fun `every chunk of the document is sent to the llm and all products are saved`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }

        service().runIngest(ingest, fourPages, "upload")

        verify(exactly = 4) { llmService.parseCatalogChunk(any(), any(), any()) }
        assertThat(savedProducts.map { it.mpn }).containsExactlyInAnyOrder("GD-1", "GD-2", "GD-3", "GD-4")
        val done = savedIngests.last()
        assertThat(done.status).isEqualTo("DONE")
        assertThat(done.itemsFound).isEqualTo(4)
        assertThat(done.stepLog).contains("4 chunk(s)").contains("Chunk 4/4")
    }

    @Test
    fun `products are saved in document order even when llm calls run in parallel`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            val chunk = firstArg<String>()
            if (chunk.contains("PAGE-1")) Thread.sleep(150) // first chunk finishes last
            ok(productFor(chunk))
        }

        service(parallelism = 4).runIngest(ingest, fourPages, "upload")

        assertThat(savedProducts.map { it.mpn }).containsExactly("GD-1", "GD-2", "GD-3", "GD-4")
    }

    @Test
    fun `progress is recorded while the ingest is still running`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }

        service(parallelism = 1).runIngest(ingest, fourPages, "upload")

        val running = savedIngests.filter { it.status != "DONE" && it.itemsFound != null }
        assertThat(running.map { it.itemsFound }).contains(1, 2, 3)
    }

    @Test
    fun `chunk cap stops early, says so, and does not mark unseen products stale`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        existingProducts.add(Product(id = 1L, supplier = supplier, productClass = productClass, name = "Old", source = "upload"))

        service(maxChunks = 2).runIngest(ingest, fourPages, "upload")

        verify(exactly = 2) { llmService.parseCatalogChunk(any(), any(), any()) }
        assertThat(savedIngests.last().stepLog).contains("capped")
        assertThat(savedProducts).noneMatch { it.name == "Old" && it.isStale }
    }

    @Test
    fun `full clean run still marks unseen upload products stale`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        existingProducts.add(Product(id = 1L, supplier = supplier, productClass = productClass, name = "Old", source = "upload"))

        service().runIngest(ingest, fourPages, "upload")

        assertThat(savedProducts).anyMatch { it.name == "Old" && it.isStale }
    }

    @Test
    fun `a failing chunk is logged and skipped without marking products stale`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            val chunk = firstArg<String>()
            if (chunk.contains("PAGE-2")) throw LlmException("LLM API error 529: Overloaded")
            ok(productFor(chunk))
        }
        existingProducts.add(Product(id = 1L, supplier = supplier, productClass = productClass, name = "Old", source = "upload"))

        service().runIngest(ingest, fourPages, "upload")

        val done = savedIngests.last()
        assertThat(done.status).isEqualTo("DONE")
        assertThat(done.itemsFound).isEqualTo(3)
        assertThat(done.stepLog).contains("Chunk 2/4 failed: LLM API error 529: Overloaded")
        assertThat(savedProducts).noneMatch { it.name == "Old" && it.isStale }
    }

    @Test
    fun `a credit or auth error stops the ingest immediately`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } throws
            LlmException("LLM API error 400: Your credit balance is too low to access the Anthropic API.")

        assertThatThrownBy { service(parallelism = 1).runIngest(ingest, fourPages, "upload") }
            .isInstanceOf(LlmException::class.java)
            .hasMessageContaining("credit balance is too low")

        verify(exactly = 1) { llmService.parseCatalogChunk(any(), any(), any()) }
    }

    @Test
    fun `three consecutive chunk failures stop the ingest`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } throws LlmException("LLM API error 529: Overloaded")

        assertThatThrownBy { service(parallelism = 1).runIngest(ingest, fourPages, "upload") }
            .isInstanceOf(LlmException::class.java)
            .hasMessageContaining("3 consecutive chunks failed")

        verify(exactly = 3) { llmService.parseCatalogChunk(any(), any(), any()) }
    }

    /** Eight 40-char table rows on one page, fitting in a single 500-char chunk. */
    private val denseTable = (1..8).joinToString("\n") { "ROW-$it ".padEnd(40, '.') }

    /** A model that fits [perAnswer] rows per answer and skips rows it is told were already extracted. */
    private fun limitedModel(perAnswer: Int) {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            val done = thirdArg<List<String>>().toSet()
            val remaining = rowsIn(firstArg()).filter { it.mpn !in done }
            CatalogBatchResult(remaining.take(perAnswer), truncated = remaining.size > perAnswer)
        }
    }

    @Test
    fun `a cut-off answer is continued on the whole chunk until every row is extracted`() {
        limitedModel(perAnswer = 3)

        service(chunkChars = 500).runIngest(ingest, denseTable, "upload")

        assertThat(savedProducts.map { it.mpn }).containsExactly("GD-1", "GD-2", "GD-3", "GD-4", "GD-5", "GD-6", "GD-7", "GD-8")
        // every call sees the whole chunk (so table headings stay in view), with the ids already extracted
        verify(exactly = 3) { llmService.parseCatalogChunk(denseTable, any(), any()) }
        verify { llmService.parseCatalogChunk(denseTable, any(), listOf("GD-1", "GD-2", "GD-3")) }
        verify { llmService.parseCatalogChunk(denseTable, any(), listOf("GD-1", "GD-2", "GD-3", "GD-4", "GD-5", "GD-6")) }
        val done = savedIngests.last()
        assertThat(done.stepLog).contains("Chunk 1/1: 8 product(s) (asked again for what was missing, 3 calls)")
        assertThat(done.stepLog).doesNotContain("WARNING")
        assertThat(done.status).isEqualTo("DONE")
    }

    @Test
    fun `a chunk still cut off after the maximum number of calls is flagged and does not stale products`() {
        limitedModel(perAnswer = 1)
        val sixteenRows = (1..16).joinToString("\n") { "ROW-$it ".padEnd(20, '.') }
        existingProducts.add(Product(id = 1L, supplier = supplier, productClass = productClass, name = "Old", source = "upload"))

        service(chunkChars = 500).runIngest(ingest, sixteenRows, "upload")

        verify(exactly = 8) { llmService.parseCatalogChunk(any(), any(), any()) }
        assertThat(savedProducts.mapNotNull { it.mpn }).hasSize(8)
        assertThat(savedIngests.last().stepLog).contains("WARNING: some rows may be missing")
        assertThat(savedProducts).noneMatch { it.name == "Old" && it.isStale }
    }

    @Test
    fun `continuation stops when a call returns nothing new`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            CatalogBatchResult(rowsIn(firstArg()).take(2), truncated = true) // ignores the already-extracted list
        }

        service(chunkChars = 500).runIngest(ingest, denseTable, "upload")

        verify(exactly = 2) { llmService.parseCatalogChunk(any(), any(), any()) }
        assertThat(savedProducts.map { it.mpn }).containsExactly("GD-1", "GD-2")
        assertThat(savedIngests.last().stepLog).contains("WARNING: some rows may be missing")
    }

    @Test
    fun `continuation identifies products by item number before part number`() {
        val calls = mutableListOf<List<String>>()
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            calls.add(thirdArg())
            if (calls.size == 1) CatalogBatchResult(listOf(
                ParsedProduct("AC Motor", "Motor A", "5KC46", null, "JOD", mapOf("item_no" to "44D126")),
                ParsedProduct("AC Motor", "Motor B", null, null, "JOD", emptyMap())
            ), truncated = true)
            else ok(emptyList())
        }
        every { productClassRepo.findByNameIgnoreCase("AC Motor") } returns productClass

        service(chunkChars = 500).runIngest(ingest, denseTable, "upload")

        assertThat(calls[1]).containsExactly("44D126", "Motor B")
    }

    @Test
    fun `re-uploading the same catalog reuses cached chunks without calling the llm`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        service().runIngest(ingest, fourPages, "upload")
        verify(exactly = 4) { llmService.parseCatalogChunk(any(), any(), any()) }
        savedProducts.clear()
        savedIngests.clear()

        service().runIngest(ingest, fourPages, "upload")

        verify(exactly = 4) { llmService.parseCatalogChunk(any(), any(), any()) } // no new calls
        assertThat(savedProducts.map { it.mpn }).containsExactly("GD-1", "GD-2", "GD-3", "GD-4")
        assertThat(savedIngests.last().stepLog).contains("Chunk 1/4: 1 product(s) (from cache)")
    }

    @Test
    fun `cache is keyed by model so switching models extracts again`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        service(model = "model-a").runIngest(ingest, fourPages, "upload")

        service(model = "model-b").runIngest(ingest, fourPages, "upload")

        verify(exactly = 8) { llmService.parseCatalogChunk(any(), any(), any()) }
        assertThat(chunkCache).hasSize(8)
    }

    @Test
    fun `a chunk still cut off is not cached`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            CatalogBatchResult(rowsIn(firstArg()).take(2), truncated = true)
        }

        service(chunkChars = 500).runIngest(ingest, denseTable, "upload")

        assertThat(chunkCache).isEmpty()
    }

    @Test
    fun `cached products keep their specs`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        service().runIngest(ingest, fourPages, "upload")
        savedProducts.clear()

        service().runIngest(ingest, fourPages, "upload")

        assertThat(savedProducts.first { it.mpn == "GD-3" }.attributes).contains("\"range_ppm\":3.0")
    }

    @Test
    fun `a failed continuation call keeps the products already extracted and flags the chunk`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            if (thirdArg<List<String>>().isEmpty()) CatalogBatchResult(rowsIn(firstArg()).take(3), truncated = true)
            else throw LlmException("Failed to parse LLM JSON: I need to extract products not already in the list.")
        }
        existingProducts.add(Product(id = 1L, supplier = supplier, productClass = productClass, name = "Old", source = "upload"))

        service(chunkChars = 500).runIngest(ingest, denseTable, "upload")

        assertThat(savedProducts.mapNotNull { it.mpn }).containsExactly("GD-1", "GD-2", "GD-3")
        val done = savedIngests.last()
        assertThat(done.status).isEqualTo("DONE")
        assertThat(done.stepLog).contains("Chunk 1/1: 3 product(s) (WARNING: some rows may be missing")
        assertThat(done.stepLog).doesNotContain("Chunk 1/1 failed")
        assertThat(savedProducts).noneMatch { it.name == "Old" && it.isStale }
        assertThat(chunkCache).isEmpty()
    }

    @Test
    fun `a fatal error on a continuation call still stops the ingest`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers {
            if (thirdArg<List<String>>().isEmpty()) CatalogBatchResult(rowsIn(firstArg()).take(3), truncated = true)
            else throw LlmException("LLM API error 400: Your credit balance is too low to access the Anthropic API.")
        }

        assertThatThrownBy { service(chunkChars = 500, parallelism = 1).runIngest(ingest, denseTable, "upload") }
            .hasMessageContaining("credit balance is too low")
    }

    @Test
    fun `attribute definitions are synced for the classes an import touched`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        val schema = mockk<AttributeSchemaService>()
        every { schema.syncClasses(any(), any(), any()) } returns AttributeSchemaService.SyncResult(added = 2, fixed = 1)
        every { schema.canonicalize(any(), any()) } answers { secondArg() }
        val svc = CatalogIngestService(
            supplierRepo, productClassRepo, attrDefRepo, productRepo,
            productPriceRepo, priceHistoryRepo, ingestRepo, llmService, unitService, docParser,
            chunkChars = 50, schemaService = schema
        )

        svc.runIngest(ingest, fourPages, "upload")

        verify(exactly = 1) { schema.syncClasses(setOf(10L), false, match { it.isNotEmpty() }) }
        assertThat(savedIngests.last().stepLog).contains("Attribute definitions: 2 added, 1 corrected, 0 identifier(s) removed")
        assertThat(savedIngests.last().status).isEqualTo("DONE")
    }

    @Test
    fun `a failing attribute sync does not fail the import`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } answers { ok(productFor(firstArg())) }
        val schema = mockk<AttributeSchemaService>()
        every { schema.syncClasses(any(), any(), any()) } throws RuntimeException("db hiccup")
        every { schema.canonicalize(any(), any()) } answers { secondArg() }
        val svc = CatalogIngestService(
            supplierRepo, productClassRepo, attrDefRepo, productRepo,
            productPriceRepo, priceHistoryRepo, ingestRepo, llmService, unitService, docParser,
            chunkChars = 50, schemaService = schema
        )

        svc.runIngest(ingest, fourPages, "upload")

        assertThat(savedIngests.last().status).isEqualTo("DONE")
        assertThat(savedIngests.last().stepLog).contains("Attribute definitions were not updated: db hiccup")
    }

    private fun breaker(n: Int, amps: Any = n) = ParsedProduct("Gas Detector", "Breaker $n", "1SDA0670${n}R1", null, null, mapOf("item_no" to "1SDA0670${n}R1", "rated_current_a" to amps))
    private val breakers = "In (A) Ordering code L.P. (₹)\n" + (10..29).joinToString("\n") { "$it 1SDA0670${it}R1 1,250" }

    @Test
    fun `a part full of order codes answered with no products makes the import incomplete and is not cached`() {
        every { llmService.parseCatalogChunk(any(), any(), any(), any()) } returns ok(emptyList())
        existingProducts.add(Product(id = 1L, supplier = supplier, productClass = productClass, name = "Old", source = "upload"))

        service(chunkChars = 5000).runIngest(ingest, breakers, "upload")

        val done = savedIngests.last()
        assertThat(done.complete).isFalse()
        assertThat(done.stepLog).contains("WARNING: 20 of 20 printed order codes have no product, for example 1SDA067010R1", "NOT COMPLETE")
        assertThat(savedProducts).noneMatch { it.isStale }
        assertThat(chunkCache.values).noneMatch { it.productCount == 0 }
    }

    @Test
    fun `the second question brings the lost rows, and the import is complete`() {
        every { llmService.parseCatalogChunk(any(), any(), any(), any()) } answers {
            ok(lastArg<List<String>>().map { breaker(it.substring(8, 10).toInt()) })
        }

        service(chunkChars = 5000).runIngest(ingest, breakers, "upload")

        assertThat(savedProducts).hasSize(20)
        assertThat(savedIngests.last().complete).isTrue()
        assertThat(savedIngests.last().stepLog).doesNotContain("WARNING")
        assertThat(chunkCache.values.single().productCount).isEqualTo(20)
    }

    @Test
    fun `a figure read two ways for one code is left out and asked about`() {
        every { llmService.parseCatalogChunk(any(), any(), any()) } returns ok((10..29).map { breaker(it) } + breaker(12, amps = 13))
        every { productRepo.findAllById(any()) } answers { firstArg<Iterable<Long>>().toSet().let { ids -> savedProducts.filter { it.id in ids } } }

        service(chunkChars = 5000).runIngest(ingest, breakers, "upload")

        val product = savedProducts.single { it.mpn == "1SDA067012R1" }
        assertThat(product.attributes).doesNotContain("rated_current_a")
        assertThat(asked.map { listOf(it.productId, it.field, it.oldValue, it.newValue, it.staged) }).containsExactly(listOf(product.id, "rated_current_a", "12", "13", false))
        assertThat(savedIngests.last().stepLog).contains("1SDA067012R1 rated_current_a 12 or 13")
    }

    @Test
    fun `a price is stored in the document's currency and not in the one a model guessed`() {
        val stored = mutableListOf<ProductPrice>()
        every { productPriceRepo.findById(any()) } returns java.util.Optional.empty()
        every { productPriceRepo.save(any()) } answers { firstArg<ProductPrice>().also { stored += it } }
        every { llmService.parseCatalogChunk(any(), any(), any()) } returns ok((10..29).map { breaker(it).copy(price = java.math.BigDecimal(1250), currency = "JOD") })

        service(chunkChars = 5000).runIngest(ingest, breakers, "upload")

        assertThat(stored.map { it.currency }).hasSize(20).containsOnly("INR")
    }

    @Test
    fun `a value from another row of the table is corrected and logged`() {
        // Ten codes and their currents, drawn column by column: the text of the page does not say which belong together.
        val rows = (10..19).toList()
        val pdf = org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
            val page = org.apache.pdfbox.pdmodel.PDPage().also(doc::addPage)
            org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page).use { c ->
                fun text(x: Float, y: Float, s: String) { c.beginText(); c.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 8f); c.newLineAtOffset(x, y); c.showText(s); c.endText() }
                text(50f, 718f, "In (A)"); text(150f, 718f, "Ordering code")
                rows.forEachIndexed { i, a -> text(50f, 700f - 18 * i, "$a") }
                rows.forEachIndexed { i, a -> text(150f, 700f - 18 * i, "1SDA0670${a}R1") }
                (-1..9).forEach { i -> c.moveTo(45f, 694f - 18 * i); c.lineTo(230f, 694f - 18 * i); c.stroke() }
            }
            java.io.ByteArrayOutputStream().also(doc::save).toByteArray()
        }
        every { llmService.parseCatalogChunk(any(), any(), any()) } returns ok(rows.map { breaker(it, amps = maxOf(10, it - 1)) })

        service(chunkChars = 5000).runIngest(ingest, DocumentParsingService().extractText(pdf, "pdf"), "upload", pdf = pdf)

        assertThat(savedProducts.map { Regex("""rated_current_a"?:\s*"?(\d+)""").find(it.attributes)!!.groupValues[1] }).isEqualTo(rows.map { "$it" })
        assertThat(savedIngests.last().stepLog).contains("9 value(s) on 9 product(s) were read from another row", "1SDA067011R1 rated_current_a 10 is 11")
    }
}
