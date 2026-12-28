package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.domain.CatalogDiff.Change
import com.rfp.domain.CatalogDiff.Resolution
import com.rfp.service.CatalogBatchResult
import com.rfp.dto.ParsedProduct
import com.rfp.repository.*
import com.rfp.dto.AttributeDefDto
import com.rfp.dto.ClassDefinition
import com.rfp.service.CatalogIngestService
import com.rfp.service.LlmException
import com.rfp.service.LlmService
import com.rfp.service.UnitNormalizationService
import com.rfp.service.catalog.CatalogRefreshService.Group
import io.mockk.every
import io.mockk.mockk
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** §4.3: a second edition through the real import, against Postgres. Rolled back. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class CatalogRefreshDbTest(
    @Autowired val suppliers: SupplierRepository, @Autowired val classes: ProductClassRepository, @Autowired val defs: AttributeDefRepository, @Autowired val products: ProductRepository,
    @Autowired val prices: ProductPriceRepository, @Autowired val history: ProductPriceHistoryRepository, @Autowired val ingests: CatalogIngestRepository, @Autowired val attributes: ProductAttributeRepository,
    @Autowired val staged: StagedProductRepository, @Autowired val diffs: CatalogDiffRepository, @Autowired val jdbc: JdbcTemplate, @Autowired val em: EntityManager,
) {
    private val reviewer = UUID.randomUUID()
    private val refresh by lazy { CatalogRefreshService(suppliers, ingests, products, classes, defs, attributes, prices, history, staged, diffs) }
    private val review by lazy { CatalogReviewService(diffs, attributes, defs, refresh) }
    private var answer = CatalogBatchResult(emptyList(), truncated = false)
    private val llm = mockk<LlmService> {
        every { withIngest(any(), any<() -> Any>()) } answers { secondArg<() -> Any>()() }
        every { parseCatalogChunk(any(), any(), any()) } answers { answer }
    }
    private val service by lazy { CatalogIngestService(suppliers, classes, defs, products, prices, history, ingests, llm, UnitNormalizationService(jdbc), mockk(), refresh = refresh) }
    private lateinit var supplier: Supplier
    private lateinit var breaker: ProductClass
    private lateinit var ka: AttributeDef

    @BeforeEach
    fun setUp() {
        val tag = UUID.randomUUID().toString().take(8)
        supplier = suppliers.save(Supplier(name = "S-$tag"))
        breaker = classes.save(ProductClass(name = "MCCB-$tag"))
        ka = defs.save(AttributeDef(productClass = breaker, name = "breaking_capacity_ka", label = "Icu", datatype = "numeric", matchOp = "gte", canonicalUnit = "kA"))
        defs.save(AttributeDef(productClass = breaker, name = "mounting", label = "Mounting", datatype = "text", matchOp = "eq"))
    }

    private fun item(mpn: String, price: String? = "10", name: String = "Breaker $mpn", vararg specs: Pair<String, Any>) =
        ParsedProduct(breaker.name, name, mpn, price?.let(::BigDecimal), "JOD", mapOf(*specs))

    private fun import(vararg items: ParsedProduct, partial: Boolean = false): CatalogIngest {
        answer = CatalogBatchResult(items.toList(), truncated = partial)
        val run = ingests.save(CatalogIngest(supplier = suppliers.findById(supplier.id).get(), kind = "admin_upload", filename = "c.xlsx", status = "RUNNING", startedAt = Instant.now()))
        service.runIngest(run, "catalog text", "upload")
        em.flush(); em.clear()
        return ingests.findById(run.id).get()
    }

    private fun product(mpn: String) = products.findAllBySupplierIdAndMpnIgnoreCase(supplier.id, mpn).single()
    private fun specs(mpn: String) = ObjectMapper().readTree(product(mpn).attributes)
    private fun waiting(run: CatalogIngest) = diffs.findByIngestIdAndStagedTrueAndResolution(run.id, Resolution.PENDING)
    private fun CatalogIngest.on(field: String) = waiting(this).single { it.field == field }
    private fun asOf() = suppliers.findById(supplier.id).get().catalogAsOf
    private fun first() = import(item("A1", specs = arrayOf("breaking_capacity_ka" to 25)), item("A2", specs = arrayOf("breaking_capacity_ka" to 36, "mounting" to "fixed")))
    private fun checked(mpn: String, value: String) = attributes.save(ProductAttribute(productId = product(mpn).id, attrDefId = ka.id, valueNum = BigDecimal(value), valueCanonical = BigDecimal(value), unit = "kA",
        provenance = Provenance.HUMAN, verifiedBy = reviewer, verifiedAt = Instant.now()))

    @Test
    fun `the first import fills the catalog and the second changes nothing by itself`() {
        val one = first()
        assertThat(one.staged).isFalse()
        assertThat(asOf()).isNotNull()
        val before = asOf()

        val two = import(item("A1", "12.5", specs = arrayOf("breaking_capacity_ka" to 30, "mounting" to "fixed")), item("A3"))

        assertThat(two.staged to two.complete).isEqualTo(true to true)
        assertThat(two.stepLog).contains("1 new product(s), 3 changed value(s), 1 product(s) no longer listed").contains("nothing has changed yet")
        assertThat(products.findBySupplierId(supplier.id).map { it.mpn }).containsExactlyInAnyOrder("A1", "A2")
        assertThat(specs("A1")["breaking_capacity_ka"].asInt()).isEqualTo(25)
        assertThat(product("A2").offered).isTrue()
        assertThat(asOf()).isEqualTo(before)
        assertThat(waiting(two).map { Triple(it.field, it.oldValue, it.newValue) }).containsExactlyInAnyOrder(
            Triple("product.price", "10 JOD", "12.5 JOD"), Triple("breaking_capacity_ka", "25 kA", "30 kA"), Triple("mounting", null, "fixed"),
            Triple(null, null, "Breaker A3"), Triple(null, "active", "obsolete"))
    }

    @Test
    fun `one part number with two ratings or two prices stays two products in every edition`() {
        val rows = arrayOf(item("T1", "10", specs = arrayOf("breaking_capacity_ka" to 25)), item("T1", "10", specs = arrayOf("breaking_capacity_ka" to 36)), item("T2", "10"), item("T2", "13.8"))
        import(*rows)
        fun all() = products.findBySupplierId(supplier.id).map { it.mpn to (ObjectMapper().readTree(it.attributes)["breaking_capacity_ka"]?.asInt() ?: prices.findById(it.id).get().price!!.toDouble()) }
        assertThat(all()).containsExactlyInAnyOrder("T1" to 25, "T1" to 36, "T2" to 10.0, "T2" to 13.8)
        assertThat(waiting(import(*rows))).isEmpty()

        val three = import(*rows, item("T1", "10", specs = arrayOf("breaking_capacity_ka" to 50)), item("N1", specs = arrayOf("breaking_capacity_ka" to 6)), item("N1", specs = arrayOf("breaking_capacity_ka" to 10)))
        assertThat(waiting(three).map { it.newValue }).containsExactlyInAnyOrder("Breaker T1", "Breaker N1", "Breaker N1")
        refresh.acceptAll(three.id, Group.ALL, reviewer)
        em.flush(); em.clear()
        assertThat(all()).hasSize(7).contains("T1" to 50, "N1" to 6, "N1" to 10)
    }

    @Test
    fun `an unusable answer about a new class costs its definitions and not the import`() {
        val pump = "Pump-${UUID.randomUUID()}"; val fan = "Fan-${UUID.randomUUID()}"
        every { llm.defineClass(pump, any()) } throws LlmException("LLM response is not JSON")
        // It answers with the name of another class that exists.
        every { llm.defineClass(fan, any()) } returns ClassDefinition(breaker.name, listOf(AttributeDefDto("flow_m3h", "Flow", "numeric", "gte", "m3/h")))

        val run = import(item("P1").copy(className = pump), item("F1").copy(className = fan), item("A1"))

        assertThat(run.status to run.complete).isEqualTo("DONE" to true)
        assertThat(listOf("P1", "F1", "A1").map { classes.findById(product(it).productClass!!.id).get().name }).containsExactly(pump, fan, breaker.name)
        assertThat(defs.findByProductClassId(product("F1").productClass!!.id).map { it.name }).containsExactly("flow_m3h")
    }

    @Test
    fun `accepting everything makes the live catalog the new edition`() {
        first()
        attributes.save(ProductAttribute(productId = product("A1").id, attrDefId = ka.id, valueNum = BigDecimal("25"), unit = "kA", provenance = Provenance.LLM_PARSE, confidence = 0.6f, sourceAnchor = """{"page":1}"""))
        val two = import(item("A1", "12.5", specs = arrayOf("breaking_capacity_ka" to 30)), item("A3", "7", specs = arrayOf("breaking_capacity_ka" to 50)))

        val done = refresh.acceptAll(two.id, Group.ALL, reviewer)
        em.flush(); em.clear()

        assertThat(done.applied to done.left).isEqualTo(4 to 0)
        assertThat(specs("A1")["breaking_capacity_ka"].asInt()).isEqualTo(30)
        // The matcher lets the row win over the JSON, so a row left behind would undo the change.
        val row = attributes.findByProductId(product("A1").id).single()
        assertThat(row.valueNum).isEqualByComparingTo("30")
        assertThat(row.provenance to row.sourceAnchor).isEqualTo(Provenance.LLM_PARSE to null)
        assertThat(prices.findById(product("A1").id).get().price).isEqualByComparingTo("12.5")
        assertThat(jdbc.queryForList("SELECT price FROM product_price_history WHERE product_id = ?", BigDecimal::class.java, product("A1").id).single()).isEqualByComparingTo("10")
        assertThat(prices.findById(product("A3").id).get().price).isEqualByComparingTo("7")
        assertThat(product("A2").lifecycle to product("A2").offered).isEqualTo("obsolete" to false)
        assertThat(asOf()).isEqualTo(two.startedAt)
        assertThat(done.toAnchor).containsExactlyInAnyOrder(product("A1").id, product("A3").id)

        // The same edition once more has nothing to say.
        assertThat(waiting(import(item("A1", "12.5", specs = arrayOf("breaking_capacity_ka" to 30.0)), item("A3", "7", specs = arrayOf("breaking_capacity_ka" to 50))))).isEmpty()
    }

    @Test
    fun `a checked value is never changed with a group, and keeping it settles the question`() {
        first(); checked("A1", "25")
        val again = arrayOf(item("A1", specs = arrayOf("breaking_capacity_ka" to 30)), item("A2", specs = arrayOf("breaking_capacity_ka" to 36, "mounting" to "fixed")))
        val two = import(*again)
        val conflict = two.on("breaking_capacity_ka")
        assertThat(conflict.change).isEqualTo(Change.CONFLICT_WITH_VERIFIED)

        assertThat(refresh.acceptAll(two.id, Group.ALL, reviewer).let { it.applied to it.left }).isEqualTo(0 to 1)
        review.reject(conflict.id, reviewer)
        assertThat(attributes.findByProductId(product("A1").id).single().valueNum).isEqualByComparingTo("25")
        assertThat(asOf()).isEqualTo(two.startedAt)

        val three = import(*again)
        assertThat(waiting(three)).isEmpty()
        assertThat(three.stepLog).contains("1 difference(s) were turned down before")
        assertThat(asOf()).isEqualTo(three.startedAt)
    }

    @Test
    fun `a value checked after the comparison is left alone by a group`() {
        first()
        val two = import(item("A1", specs = arrayOf("breaking_capacity_ka" to 30)), item("A2", specs = arrayOf("breaking_capacity_ka" to 36, "mounting" to "fixed")))
        checked("A1", "28")
        assertThat(refresh.acceptAll(two.id, Group.ALL, reviewer).left).isEqualTo(1)
        assertThat(attributes.findByProductId(product("A1").id).single().valueNum).isEqualByComparingTo("28")
    }

    @Test
    fun `one decision is a person's statement`() {
        first()
        val two = import(item("A1", "11", "Breaker A1 new", "breaking_capacity_ka" to 30), item("A2", specs = arrayOf("breaking_capacity_ka" to 40)))
        val (a1, a2) = waiting(two).filter { it.field == "breaking_capacity_ka" }.sortedBy { it.newValue }
        review.accept(a1.id, reviewer)
        review.fix(a2.id, "38 kA", reviewer)
        review.reject(two.on("mounting").id, reviewer)
        review.fix(two.on("product.price").id, "11.25", reviewer)
        review.accept(two.on("product.name").id, reviewer)
        em.flush(); em.clear()

        fun row(mpn: String, def: String) = attributes.findByProductId(product(mpn).id).single { a -> defs.findById(a.attrDefId).get().name == def }
        assertThat(row("A1", "breaking_capacity_ka").let { it.valueNum!!.toInt() to it.provenance }).isEqualTo(30 to Provenance.HUMAN)
        assertThat(row("A2", "breaking_capacity_ka").let { it.valueNum!!.toInt() to it.provenance }).isEqualTo(38 to Provenance.HUMAN)
        assertThat(specs("A2")["breaking_capacity_ka"].asInt()).isEqualTo(38)
        assertThat(row("A2", "mounting").let { it.valueText to it.provenance }).isEqualTo("fixed" to Provenance.HUMAN)
        assertThat(prices.findById(product("A1").id).get().price).isEqualByComparingTo("11.25")
        assertThat(product("A1").name).isEqualTo("Breaker A1 new")
        assertThat(asOf()).isEqualTo(two.startedAt)
        assertThatThrownBy { review.accept(a1.id, reviewer) }.hasMessageContaining("already")
    }

    @Test
    fun `a partial reading reports nothing as missing and does not make the catalog current`() {
        first()
        val before = asOf()
        val two = import(item("A1", "11", specs = arrayOf("breaking_capacity_ka" to 25)), partial = true)
        assertThat(waiting(two).map { it.field }).containsExactly("product.price")
        refresh.acceptAll(two.id, Group.PRICES, reviewer)
        assertThat(asOf()).isEqualTo(before)
    }

    @Test
    fun `a newer edition asks its own questions in place of the older one's`() {
        first()
        val rest = item("A2", specs = arrayOf("breaking_capacity_ka" to 36, "mounting" to "fixed"))
        val two = import(item("A1", "11", specs = arrayOf("breaking_capacity_ka" to 25)), item("B1"), item("B2"), rest)
        val part = import(item("A1", "12", specs = arrayOf("breaking_capacity_ka" to 25)), item("B1"), partial = true)
        assertThat(waiting(two).map { it.newValue }).containsExactly("Breaker B2")
        assertThat(waiting(part)).hasSize(2)

        val three = import(item("A1", "13", specs = arrayOf("breaking_capacity_ka" to 25)), item("B1"), rest)
        assertThat(waiting(two) + waiting(part)).isEmpty()
        assertThatThrownBy { refresh.stillCurrent(supplier.id) }.hasMessageContaining("waiting")
        assertThat(refresh.discard(three.id)).isEqualTo(2)
        assertThat(products.findBySupplierId(supplier.id)).hasSize(2)
        assertThat(asOf()).isNotEqualTo(three.startedAt)
        assertThat(refresh.stillCurrent(supplier.id).catalogAsOf).isAfter(three.startedAt)
    }

    @Test
    fun `a product kept although missing is asked about again, a refused new one is not, and an obsolete one can return`() {
        first()
        val two = import(item("A1", specs = arrayOf("breaking_capacity_ka" to 25)), item("B1"))
        refresh.keepMissing(two.id, reviewer)
        review.reject(waiting(two).single().id, reviewer)
        assertThat(product("A2").offered).isTrue()

        val three = import(item("A1", specs = arrayOf("breaking_capacity_ka" to 25)), item("B1"))
        assertThat(waiting(three).map { it.change }).containsExactly(Change.DISAPPEARED)
        refresh.acceptAll(three.id, Group.MISSING, reviewer)
        em.flush(); em.clear()

        val four = import(item("A1", specs = arrayOf("breaking_capacity_ka" to 25)), item("A2", specs = arrayOf("breaking_capacity_ka" to 36, "mounting" to "fixed")))
        review.accept(four.on("product.listed").id, reviewer)
        em.flush(); em.clear()
        assertThat(product("A2").offered).isTrue()
    }

    @Test
    fun `an edition that says the same becomes the source of values that had none`() {
        first()
        val sheet = org.apache.poi.xssf.usermodel.XSSFWorkbook().use { wb ->
            wb.createSheet("Catalog").apply { listOf(listOf("Part", "kA"), listOf("A1", "25"), listOf("A2", "40")).forEachIndexed { r, cells -> createRow(r).let { row -> cells.forEachIndexed { c, v -> row.createCell(c).setCellValue(v) } } } }
            java.io.ByteArrayOutputStream().also(wb::write).toByteArray()
        }
        val anchors = CatalogAnchorService(mockk(), products, defs, attributes, diffs)
        val service = CatalogIngestService(suppliers, classes, defs, products, prices, history, ingests, llm, UnitNormalizationService(jdbc), mockk(), refresh = refresh, anchorService = anchors)
        answer = CatalogBatchResult(listOf(item("A1", specs = arrayOf("breaking_capacity_ka" to 25)), item("A2", specs = arrayOf("breaking_capacity_ka" to 40, "mounting" to "fixed"))), truncated = false)
        val run = ingests.save(CatalogIngest(supplier = suppliers.findById(supplier.id).get(), kind = "admin_upload", filename = "c.xlsx", status = "RUNNING", startedAt = Instant.now()))
        service.runIngest(run, "catalog text", "upload", sheet = sheet)
        em.flush(); em.clear()

        assertThat(attributes.findByProductId(product("A1").id).single().sourceAnchor).contains("B2")
        assertThat(attributes.findByProductId(product("A2").id)).describedAs("its value is still to be decided").isEmpty()
        assertThat(waiting(ingests.findById(run.id).get()).map { it.field }).containsExactly("breaking_capacity_ka")
        assertThat(diffs.findByIngestId(run.id)).describedAs("nothing to review about a source").hasSize(1)
    }

    @Test
    fun `the counts for the overview keep prices apart`() {
        first()
        val two = import(item("A1", "11", specs = arrayOf("breaking_capacity_ka" to 30)), item("A2", specs = arrayOf("breaking_capacity_ka" to 36, "mounting" to "fixed")))
        assertThat(diffs.countStaged(Resolution.PENDING).filter { it[0] == two.id }.map { it.drop(1) }).containsExactlyInAnyOrder(listOf(Change.FIELD_CHANGED, true, 1L), listOf(Change.FIELD_CHANGED, false, 1L))
        assertThat(products.supplierIds()).contains(supplier.id)
    }

    @Test
    fun `a catalog is due after its interval and mentioned to clients only much later`() {
        val age = CatalogAge(90).apply { clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC) }
        fun checked(day: String) = Instant.parse("${day}T00:00:00Z")
        assertThat(age.due(supplier)).isTrue()
        assertThat(age.due(supplier.copy(catalogAsOf = checked("2026-12-01")))).isFalse()
        assertThat(age.due(supplier.copy(catalogAsOf = checked("2026-11-01")))).isTrue()
        assertThat(age.note(checked("2026-11-01"))).isNull()
        assertThat(age.oldSince(checked("2026-09-01"))).isEqualTo(LocalDate.of(2026, 9, 1))
        assertThat(age.note(null)).isNull()
    }
}
