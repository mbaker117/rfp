package com.rfp.job

import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.*
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.llm.ModelRouter
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** A catalog read through a batch: it waits in the database, and one job goes on with it. Committed, because the worker threads have connections of their own. */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CatalogBatchDbTest(
    @Autowired val suppliers: SupplierRepository, @Autowired val classes: ProductClassRepository, @Autowired val defs: AttributeDefRepository, @Autowired val products: ProductRepository,
    @Autowired val prices: ProductPriceRepository, @Autowired val history: ProductPriceHistoryRepository, @Autowired val ingests: CatalogIngestRepository, @Autowired val cache: CatalogChunkCacheRepository,
    @Autowired val documents: DocumentRepository, @Autowired val calls: LlmCallRepository, @Autowired val jdbc: JdbcTemplate,
) {
    private val tag = UUID.randomUUID().toString().take(8)

    /** Answers a page "ITEM-n" with product n. Counts what was asked directly and what was sent in a batch. */
    private inner class Provider : LlmClient, Batching {
        val direct = java.util.Collections.synchronizedList(mutableListOf<String>())
        var sent = emptyList<BatchRequest>()
        var batches = 0
        var ended = false
        var broken = emptySet<String>()
        var down = false
        private fun item(text: String) = Regex("ITEM-(\\d+)").find(text)!!.groupValues[1]
        private fun answer(text: String) = LlmResponse("""{"products":[{"className":"Pump $tag","name":"Pump ${item(text)}","mpn":"P-${item(text)}","attributes":{}}]}""", false, 100, 10)
        override fun modelId() = "m"
        override fun call(systemPrompt: String, userMessage: String) = callDetailed(systemPrompt, userMessage).text
        override fun callDetailed(systemPrompt: String, userMessage: String): LlmResponse =
            if ("ITEM-" !in userMessage || "purchasable products" !in systemPrompt) LlmResponse("""{"className":"Pump $tag","attributeDefs":[]}""", false) else answer(userMessage).also { direct += item(userMessage) }
        override fun submitBatch(requests: List<BatchRequest>): String { sent = requests; batches++; return "batch-$batches" }
        override fun batchEnded(batchId: String) = ended
        override fun batchAnswers(batchId: String): Map<String, LlmResponse?> {
            if (down) throw java.io.IOException("connection reset")
            return sent.associate { it.id to answer(it.userMessage).takeUnless { _ -> item(it.userMessage) in broken } }
        }
    }

    private val provider = Provider()
    private val llm by lazy { LlmService(provider, null, ModelRouter(llmCallRepo = calls, pricing = ModelPricing().apply { prices = mapOf("m" to "1/1") }).also { it.sleeper = {} }) }
    private val parser = mockk<DocumentParsingService>()
    private val store = mockk<DocumentStore>()
    private lateinit var supplier: Supplier

    private fun service(budget: String = "0", batch: Boolean = true) = CatalogIngestService(suppliers, classes, defs, products, prices, history, ingests, llm, UnitNormalizationService(jdbc), parser,
        chunkChars = 60, parallelism = 2, chunkCacheRepo = cache, model = "m-$tag", documentStore = store, batch = batch, budgetUsd = BigDecimal(budget))
    private fun job(service: CatalogIngestService) = CatalogBatchJob(ingests, service, llm)
    private fun run() = ingests.findBySupplierId(supplier.id).maxBy { it.id }
    private fun parts() = products.findBySupplierId(supplier.id).mapNotNull { it.mpn }

    @BeforeEach
    fun setUp() {
        supplier = suppliers.save(Supplier(name = "S-$tag"))
        val file = documents.save(Document(fileHash = tag.padEnd(64, '0'), filename = "c.docx", contentType = "x", byteSize = 1, kind = Document.Kind.CATALOG, storageUri = "x"))
        every { store.register(any(), any(), any(), any()) } returns (file to true)
        every { store.bytesOf(file.id) } returns byteArrayOf(1)
        every { parser.extractText(any(), "docx") } returns (1..8).joinToString("\u000C") { "ITEM-$it $tag ".padEnd(50, '.') }
    }

    @AfterEach
    fun cleanUp() {
        val own = "(SELECT id FROM catalog_ingest WHERE supplier_id = ${supplier.id})"
        listOf("DELETE FROM llm_call WHERE ingest_id IN $own", "DELETE FROM catalog_ingest WHERE supplier_id = ${supplier.id}", "DELETE FROM product WHERE supplier_id = ${supplier.id}",
            "DELETE FROM supplier WHERE id = ${supplier.id}", "DELETE FROM product_class WHERE name = 'Pump $tag'", "DELETE FROM document WHERE file_hash LIKE '$tag%'",
            "DELETE FROM catalog_chunk_cache WHERE products::text LIKE '%Pump $tag%'").forEach(jdbc::execute)
    }

    @Test
    fun `a large catalog waits for its batch and then becomes products`() {
        val service = service()
        service.ingestFile(supplier.id, byteArrayOf(1), "docx", "admin_upload", "c.docx")

        assertThat(run().status to run().batchId).isEqualTo("WAITING" to "batch-1")
        assertThat(provider.direct).describedAs("the first ones teach the batch the names of the classes").hasSize(2)
        assertThat(provider.sent).hasSize(6).allSatisfy { assertThat(it.systemPrompt).contains("Pump $tag") }
        assertThat(parts()).isEmpty()

        job(service).poll()
        assertThat(run().status).describedAs("not answered yet").isEqualTo("WAITING")

        provider.ended = true
        provider.broken = setOf("7")
        job(service).poll()

        assertThat(run().status).isEqualTo("DONE")
        assertThat(run().complete).isTrue()
        assertThat(parts()).containsExactlyInAnyOrderElementsOf((1..8).map { "P-$it" })
        assertThat(provider.direct).describedAs("only what the batch did not answer is asked again").hasSize(3).endsWith("7")
        assertThat(provider.batches).isEqualTo(1)
        assertThat(run().stepLog).contains("6 chunk(s) were sent as one batch").contains("5 chunk(s) can be used")
        val batched = calls.findAll().filter { it.ingestId == run().id && it.batch }
        assertThat(batched).hasSize(6)
        assertThat(batched.filterNot { it.failed }.map { it.costUsd!!.toPlainString() }.distinct()).describedAs("half of 110 tokens at a dollar a million").containsExactly("0.000055")
    }

    @Test
    fun `the same file is not sent twice while it waits, and a lost connection only delays`() {
        val service = service()
        repeat(2) { service.ingestFile(supplier.id, byteArrayOf(1), "docx", "admin_upload", "c.docx") }
        assertThat(provider.batches).isEqualTo(1)
        assertThat(run().status to run().errorMsg).isEqualTo("FAILED" to "This file is already being read; the import before this one waits for the answers")

        provider.ended = true; provider.down = true
        job(service).poll()
        assertThat(ingests.findBySupplierId(supplier.id).minBy { it.id }.status).isEqualTo("WAITING")
        provider.down = false
        job(service).poll()
        assertThat(ingests.findBySupplierId(supplier.id).minBy { it.id }.status).isEqualTo("DONE")
        assertThat(parts()).hasSize(8)
    }

    @Test
    fun `an answer that never comes ends in direct reading`() {
        val service = service()
        service.ingestFile(supplier.id, byteArrayOf(1), "docx", "admin_upload", "c.docx")
        ingests.save(run().copy(startedAt = Instant.now().minusSeconds(27 * 3600)))
        provider.down = true
        job(service).poll()
        assertThat(run().status).isEqualTo("DONE")
        assertThat(parts()).hasSize(8)
        assertThat(provider.direct).hasSize(8)
    }

    @Test
    fun `no batch when it is off, when there is a budget, or when nearly everything is known`() {
        service(batch = false).ingestFile(supplier.id, byteArrayOf(1), "docx", "admin_upload", "c.docx")
        assertThat(provider.batches to run().status).isEqualTo(0 to "DONE")
        service().ingestFile(supplier.id, byteArrayOf(1), "docx", "admin_upload", "c.docx")
        assertThat(provider.batches to provider.direct.size).describedAs("everything is cached by now").isEqualTo(0 to 8)

        every { parser.extractText(any(), "docx") } returns (11..18).joinToString("\u000C") { "ITEM-$it $tag ".padEnd(50, '.') }
        service(budget = "5").ingestFile(supplier.id, byteArrayOf(1), "docx", "admin_upload", "c.docx")
        assertThat(provider.batches to run().status).isEqualTo(0 to "DONE")
        assertThat(run().stepLog).contains("cannot be stopped at the import's budget")
    }
}
