package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.AttributeSchemaService
import com.rfp.service.AuditLog
import com.rfp.service.EnrichedAlt
import com.rfp.service.LlmException
import com.rfp.service.LlmResponse
import com.rfp.service.LlmService
import com.rfp.service.MatchingEngineService
import com.rfp.service.catalog.ClassMatcher
import com.rfp.service.embedding.EmbeddingClient
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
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
import java.util.UUID

/** The matcher against a real Postgres, because the SQL is what decides whether a product complies. Rolled back. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class MatchingDbTest(
    @Autowired val users: AppUserRepository, @Autowired val tenders: TenderRepository, @Autowired val lines: TenderLineRepository,
    @Autowired val tenderSuppliers: TenderSupplierRepository, @Autowired val suppliers: SupplierRepository, @Autowired val products: ProductRepository,
    @Autowired val classes: ProductClassRepository, @Autowired val defs: AttributeDefRepository, @Autowired val results: MatchResultRepository,
    @Autowired val prices: ProductPriceRepository, @Autowired val attributes: ProductAttributeRepository, @Autowired val centroids: ClassEmbeddingRepository, @Autowired val aliases: ClassAliasRepository, @Autowired val rules: MatchRuleRepository, @Autowired val audit: AuditEventRepository, @Autowired val phrases: MatchAliasRepository, @Autowired val corrections: CorrectionRepository, @Autowired val decisions: MatchDecisionRepository, @Autowired val specNames: AttributeAliasRepository, @Autowired val em: EntityManager, @Autowired val jdbc: JdbcTemplate,
) {
    private val json = ObjectMapper()
    private lateinit var supplier: Supplier
    private lateinit var mccb: ProductClass
    private lateinit var tender: Tender
    private val index by lazy { MatchIndex(jdbc) }
    private val engine by lazy { MatchingEngineService(tenders, lines, tenderSuppliers, products, defs, results, prices, index, HardFilter(jdbc), retriever, Reranker(llm), ClassScoper(classes, ClassMatcher(embeddings, centroids, aliases, classes, products, llm), retriever, llm), ComplianceChecker(HardFilter(jdbc), index, products, jdbc), classes, RuleEngine(rules, jdbc), aliasService, ConfidenceProperties(), llm) }
    private val retriever by lazy { ProductRetriever(jdbc, embeddings) }

    /** The class a model picks from the names it is offered; none by default. */
    private var classChoice: (List<String>) -> Int? = { null }

    /** Answers a rerank prompt; by default it fails, which leaves the order alone. */
    private var model: (String) -> String = { throw LlmException("no model") }
    private val asked = mutableListOf<String>()
    private val llm = mockk<LlmService> {
        every { withTender(any(), any(), any<() -> Unit>()) } answers { thirdArg<() -> Unit>()() }
        every { rerankProducts(any(), any()) } answers { asked += secondArg<String>(); LlmResponse(model(secondArg()), false) }
        every { selectClass(any(), any(), any()) } answers { classChoice(thirdArg()) }
    }

    /** Off unless a test sets [meaning]. */
    private var meaning: ((String) -> FloatArray)? = null
    private val embedded = mutableListOf<String>()
    private val embeddings = object : EmbeddingClient() {
        override val configured get() = meaning != null
        override fun model() = "test"
        override fun embed(texts: List<String>) = texts.map { embedded += it; meaning!!(it) }
    }

    @BeforeEach
    fun setUp() {
        val tag = UUID.randomUUID().toString().take(8)
        supplier = suppliers.save(Supplier(name = "S-$tag"))
        mccb = classes.save(ProductClass(name = "Switchgear-$tag"))
        listOf(Triple("poles", "numeric", "eq"), Triple("rated_current_a", "numeric", "gte"), Triple("breaking_capacity_ka", "numeric", "gte"), Triple("weight_kg", "numeric", "lte"),
            Triple("insulation_class", "text", "gte"), Triple("mounting", "text", "eq"), Triple("certifications", "text", "superset")).forEach { (n, type, op) ->
            defs.save(AttributeDef(productClass = mccb, name = n, label = n, datatype = type, matchOp = op))
        }
        val user = users.save(AppUser(username = "u-$tag", passwordHash = "x"))
        tender = tenders.save(Tender(userId = user.id, filename = "t", fileType = "pdf", status = "pending_match"))
    }

    private fun product(name: String, mpn: String? = null, change: (Product) -> Product = { it }, vararg specs: Pair<String, Any>): Product =
        products.save(change(Product(supplier = supplier, productClass = mccb, name = name, mpn = mpn, source = "upload", attributes = json.writeValueAsString(specs.toMap()))))

    private fun product(name: String, vararg specs: Pair<String, Any>) = product(name, null, { it }, *specs)

    private fun match(vararg specs: Pair<String, Any>, description: String = "a breaker", contract: String? = null, productClass: ProductClass? = mccb): MatchResult {
        val line = lines.save(TenderLine(tender = tender, rawText = "x", description = description, productClass = productClass, attributes = json.writeValueAsString(specs.toMap()), extracted = contract))
        em.flush()
        engine.matchTender(tender, listOf(supplier.id))
        em.flush()
        return results.findByLineId(line.id)!!
    }

    private fun MatchResult.verdict(name: String): String = json.readTree(attributeVerdicts).single { it["attr"].asText() == name }["verdict"].asText()
    private fun MatchResult.others(): List<JsonNode> = json.readTree(alternatives).toList()

    // ------------------------------------------------- what satisfies a requirement

    @Test
    fun `at least, at most and exactly are compared as the class defines them`() {
        product("weak", "poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 16, "weight_kg" to 80)
        product("deep", "poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 36, "weight_kg" to 200)
        product("three pole", "poles" to 3, "rated_current_a" to 63, "breaking_capacity_ka" to 36, "weight_kg" to 80)
        val right = product("right", "poles" to "4", "rated_current_a" to 100.0, "breaking_capacity_ka" to 36, "weight_kg" to 80)

        val result = match("poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 25, "weight_kg" to 100)

        assertThat(result.product?.id).isEqualTo(right.id)
        assertThat(result.status to result.score).isEqualTo("matched" to 100)
        assertThat(result.reason).isNull()
        assertThat(result.others().map { it["name"].asText() }).containsExactlyInAnyOrder("weak", "deep", "three pole")
        assertThat(result.others()).allSatisfy { assertThat(it["relaxations"]).isNotEmpty() }
    }

    @Test
    fun `fractions, ranks and conversion leftovers are read as numbers`() {
        product("a", "weight_kg" to "13 3/8", "insulation_class" to "Class H", "rated_current_a" to 101.60001)
        val result = match("weight_kg" to 14, "insulation_class" to "F", "rated_current_a" to 101.6)
        assertThat(result.status).isEqualTo("matched")
        assertThat(json.readTree(result.attributeVerdicts).first { it["attr"].asText() == "weight_kg" }["offered"].asText()).isEqualTo("13 3/8")
    }

    @Test
    fun `an adjustable product covers a value or a range inside its own, a fixed one covers no range`() {
        val adjustable = product("adjustable", "poles" to "63-100")
        product("fixed", "poles" to 80)
        assertThat(match("poles" to 80).others().size).describedAs("both answer 80").isEqualTo(1)
        assertThat(match("poles" to "70-90").product?.id).isEqualTo(adjustable.id)
        assertThat(match("poles" to "50-90").product).isNull()
    }

    @Test
    fun `all required certificates have to be there, in any order`() {
        product("one", "certifications" to "CE")
        val both = product("both", "certifications" to "UL, CE; KEMA")
        assertThat(match("certifications" to "ce, ul").product?.id).isEqualTo(both.id)
    }

    @Test
    fun `the tender's own at least outranks the usual meaning`() {
        val four = product("four", "poles" to 4)
        val contract = """{"attributes":[{"name":"poles","comparator":"gte"}]}"""
        assertThat(match("poles" to 3, contract = contract).product?.id).isEqualTo(four.id)
        assertThat(match("poles" to 3).product).isNull()
    }

    // ---------------------------------------------------------------- the verdict (M4)

    private fun MatchResult.results() = json.readTree(attributeVerdicts).associateBy { it["attr"].asText() }

    @Test
    fun `a verdict says what was asked, what is offered, why, and how sure the source is`() {
        defs.findByProductClassId(mccb.id).forEach { if (it.name == "breaking_capacity_ka") defs.save(it.copy(canonicalUnit = "kA")) }
        val p = product("p", "poles" to 4, "breaking_capacity_ka" to 36, "weight_kg" to 200, "rated_current_a" to "adjustable")
        val poles = defs.findByProductClassId(mccb.id).single { it.name == "poles" }
        attributes.save(ProductAttribute(productId = p.id, attrDefId = poles.id, valueNum = BigDecimal(4), valueCanonical = BigDecimal(4), provenance = Provenance.HUMAN))

        val line = lines.save(TenderLine(tender = tender, rawText = "x", description = "b", productClass = mccb,
            attributes = """{"poles":4,"breaking_capacity_ka":25.0,"weight_kg":100,"mounting":"din rail","colour":"grey","rated_current_a":63}"""))
        em.flush()
        val verdict = engine.check(line, listOf(p.id)).getValue(p.id)
        val by = verdict.results.associateBy { it.attr }

        assertThat(by.getValue("breaking_capacity_ka").let { listOf(it.required, it.offered, it.verdict.name, it.cause) }).containsExactly(">=25 kA", "36 kA", "COMPLIANT", null)
        assertThat(by.getValue("breaking_capacity_ka").safetyCritical).isTrue()
        assertThat(by.getValue("weight_kg").let { listOf(it.required, it.offered, it.verdict.name, it.cause) }).containsExactly("<=100", "200", "DEVIATION", "above_limit")
        assertThat(by.getValue("mounting").let { listOf(it.offered, it.verdict.name, it.cause) }).containsExactly(null, "UNVERIFIABLE", "product_missing_attr")
        assertThat(by.getValue("colour").cause).isEqualTo("no_attribute_def")
        assertThat(by.getValue("rated_current_a").let { it.offered to it.cause }).isEqualTo("adjustable" to "value_not_comparable")
        assertThat(by.getValue("poles").provenance to by.getValue("weight_kg").provenance).isEqualTo("human" to "llm_parse")
        assertThat(verdict.lineVerdict to verdict.score).isEqualTo(Answer.DEVIATION to 33)

        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(java.nio.file.Files.readString(java.nio.file.Path.of("../contracts/compliance-verdict.schema.json")))
        assertThat(schema.validate(json.valueToTree<JsonNode>(verdict))).isEmpty()
    }

    @Test
    fun `a number nobody has defined is equal or unknown, never wrong`() {
        val p = product("p", "poles" to 4, "torque_nm" to 36)
        fun verdict(want: Int) = lines.save(TenderLine(tender = tender, rawText = "x", productClass = mccb, attributes = """{"torque_nm":$want}""")).let { em.flush(); engine.check(it, listOf(p.id)).getValue(p.id).results.single() }
        assertThat(verdict(36).verdict).isEqualTo(Answer.COMPLIANT)
        assertThat(verdict(14).let { Triple(it.verdict, it.offered, it.cause) }).isEqualTo(Triple(Answer.UNVERIFIABLE, "36", "no_attribute_def"))
    }

    @Test
    fun `one known shortfall outweighs any number of unknowns, and nothing to confirm is not compliance`() {
        fun r(a: Answer, informational: Boolean = false) = AttributeResult("a", "1", "1", a, informational = informational)
        assertThat(ComplianceVerdict.aggregate(listOf(r(Answer.COMPLIANT), r(Answer.UNVERIFIABLE), r(Answer.DEVIATION)))).isEqualTo(Answer.DEVIATION)
        assertThat(ComplianceVerdict.aggregate(listOf(r(Answer.COMPLIANT), r(Answer.UNVERIFIABLE)))).isEqualTo(Answer.UNVERIFIABLE)
        assertThat(ComplianceVerdict.aggregate(listOf(r(Answer.COMPLIANT), r(Answer.DEVIATION, informational = true)))).isEqualTo(Answer.COMPLIANT)
        assertThat(ComplianceVerdict.aggregate(emptyList())).isEqualTo(Answer.UNVERIFIABLE)
        assertThat(ComplianceVerdict.aggregate(listOf(r(Answer.COMPLIANT, informational = true)))).isEqualTo(Answer.UNVERIFIABLE)
    }

    @Test
    fun `a property that is only informational is shown and costs a product nothing`() {
        defs.findByProductClassId(mccb.id).forEach { if (it.name == "mounting") defs.save(it.copy(requiredForCompliance = false)) }
        product("p", "poles" to 4, "mounting" to "plug-in")
        val result = match("poles" to 4, "mounting" to "din rail")
        assertThat(result.let { listOf(it.status, it.score, it.lineVerdict) }).containsExactly("matched", 100, "COMPLIANT")
        assertThat(result.results().getValue("mounting").let { it["verdict"].asText() to it["informational"].asBoolean() }).isEqualTo("DEVIATION" to true)
    }

    @Test
    fun `only a compliant product is called matched, and each alternative carries its own verdict`() {
        product("right", "poles" to 4)
        product("wrong", "poles" to 3, "rated_current_a" to 63)
        val result = match("poles" to 4, "rated_current_a" to 63)
        assertThat(result.let { it.status to it.lineVerdict }).isEqualTo("partial" to "UNVERIFIABLE")
        assertThat(result.engineVersion).isEqualTo(ComplianceVerdict.ENGINE)
        assertThat(result.others().single()["lineVerdict"].asText()).isEqualTo("DEVIATION")
        assertThat(match("breaking_capacity_ka" to 400).lineVerdict).describedAs("no product, no verdict").isNull()
    }

    @Test
    fun `proposals can read the alternatives exactly as the matcher writes them`() {
        val (_, second, _) = three()
        prices.save(ProductPrice(productId = second.id, price = BigDecimal("12.50"), currency = "JOD"))
        em.flush()
        val result = match("poles" to 4, description = "alpha breaker thing")
        val read = EnrichedAlt.parse(result.alternatives)
        assertThat(read.map { it.productId }).hasSize(2).isEqualTo(result.others().map { it["productId"].asLong() })
        assertThat(read.first { it.productId == second.id }.let { it.price?.toDouble() to it.lineVerdict }).isEqualTo(12.5 to "COMPLIANT")
    }

    @Test
    fun `a named product is not called matched on requirements nobody can confirm`() {
        product("Fluke 179", "FL-179", { it }, "poles" to 4)
        val result = match("mpn" to "FL-179", "poles" to 4, "breaking_capacity_ka" to 25)
        assertThat(result.let { listOf(it.status, it.reason, it.lineVerdict, it.score) }).containsExactly("partial", "named_product_unconfirmed", "UNVERIFIABLE", 66)
        assertThat(result.results().getValue("mpn")["verdict"].asText()).isEqualTo("COMPLIANT")
    }

    @Test
    fun `a chosen product no longer on offer is judged, with a note`() {
        val old = product("old", null, { it.copy(lifecycle = "obsolete") }, "poles" to 4)
        val line = lines.save(TenderLine(tender = tender, rawText = "x", productClass = mccb, attributes = """{"poles":4}"""))
        em.flush()
        val verdict = engine.check(line, listOf(old.id, 987_654_321L))
        assertThat(verdict.keys).containsExactly(old.id)
        assertThat(verdict.getValue(old.id).let { it.lineVerdict to it.stalenessNote }).isEqualTo(Answer.COMPLIANT to "This product is obsolete")
    }

    // ------------------------------------------------------------------ the ladder

    @Test
    fun `a value the product does not state is unverifiable, never a deviation, and never a match`() {
        product("silent", "poles" to 4, "rated_current_a" to 63)
        val result = match("poles" to 4, "rated_current_a" to 63, "mounting" to "din rail")
        assertThat(result.verdict("mounting")).isEqualTo("UNVERIFIABLE")
        assertThat(result.status to result.reason).isEqualTo("partial" to "requirements_set_aside")
        assertThat(result.relaxations).containsExactly("mounting")
    }

    @Test
    fun `not stating a value is preferred to stating a wrong one`() {
        product("wrong", "poles" to 4, "rated_current_a" to 63, "mounting" to "plug-in")
        val silent = product("silent", "poles" to 4, "rated_current_a" to 63)
        assertThat(match("poles" to 4, "rated_current_a" to 63, "mounting" to "din rail").product?.id).isEqualTo(silent.id)
    }

    @Test
    fun `a safety requirement is never set aside`() {
        product("weak", "poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 16)
        product("silent", "poles" to 4, "rated_current_a" to 63)
        val result = match("poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 25)
        assertThat(result.product).isNull()
        assertThat(result.status to result.reason).isEqualTo("not_found" to "no_compliant_product")
        assertThat(result.others()).hasSize(2).allSatisfy { assertThat(it["relaxations"].map(JsonNode::asText)).containsExactly("breaking_capacity_ka") }
    }

    @Test
    fun `a person can say that a property is or is not a safety matter`() {
        defs.findByProductClassId(mccb.id).forEach { if (it.name == "breaking_capacity_ka") defs.save(it.copy(safetyCritical = false)) }
        product("weak", "poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 16)
        assertThat(match("poles" to 4, "rated_current_a" to 63, "breaking_capacity_ka" to 25).relaxations).containsExactly("breaking_capacity_ka")
    }

    // ----------------------------------------------------------------------- brand

    @Test
    fun `a mandatory make is kept to, and one nobody carries is said so`() {
        product("abb", "brand" to "ABB", "poles" to 4)
        val schneider = product("se", "brand" to "Schneider Electric", "poles" to 4)
        product("none", "poles" to 4)

        assertThat(match("brand" to "Schneider", "poles" to 4).product?.id).isEqualTo(schneider.id)

        val missing = match("brand" to "Eaton", "poles" to 4)
        assertThat(missing.product).isNull()
        assertThat(missing.reason).isEqualTo("brand_not_carried")
        assertThat(missing.others()).isNotEmpty().allSatisfy { assertThat(it["relaxations"].map(JsonNode::asText)).contains("brand") }
        assertThat(match("brand" to "AB", "poles" to 4).reason).describedAs("AB is not ABB").isEqualTo("brand_not_carried")
    }

    // ------------------------------------------------------------- named products

    @Test
    fun `a named product is found by number or name, and still checked`() {
        val named = product("Fluke 179", "FL-179", { it }, "poles" to 4)
        assertThat(match("mpn" to "fl-179").let { Triple(it.product?.id, it.matchType, it.score) }).isEqualTo(Triple(named.id, "exact", 100))
        assertThat(match(description = "fluke 179").status).isEqualTo("matched")
        assertThat(match(description = "FL-179", productClass = null).product?.id).isEqualTo(named.id)

        val differs = match("mpn" to "FL-179", "poles" to 3)
        assertThat(differs.status to differs.reason).isEqualTo("partial" to "named_product_deviates")
    }

    // ----------------------------------------------------------- what is on offer

    @Test
    fun `stale, obsolete and unsellable products are not offered, unconfirmed ones are`() {
        product("stale", null, { it.copy(isStale = true) }, "poles" to 4)
        product("obsolete", null, { it.copy(lifecycle = "obsolete") }, "poles" to 4)
        product("not sold", null, { it.copy(sellable = false) }, "poles" to 4)
        assertThat(match("poles" to 4).reason).isEqualTo("no_product_in_class")
        val unknown = product("unconfirmed", "poles" to 4)
        assertThat(match("poles" to 4).product?.id).isEqualTo(unknown.id)
    }

    @Test
    fun `a line without a class or without requirements is not called matched`() {
        product("any", "poles" to 4)
        assertThat(match("poles" to 4, productClass = null).reason).isEqualTo("class_uncertain")
        assertThat(match().let { it.status to it.reason }).isEqualTo("partial" to "nothing_to_check")
    }

    // --------------------------------------------------------------- order of fit (M2)

    @Test
    fun `among products that comply, the one the line describes comes first`() {
        product("plug-in breaker for panels", "poles" to 4)
        val right = product("motor protection breaker with shunt trip", "poles" to 4)
        product("breaker", "poles" to 4)
        assertThat(match("poles" to 4, description = "breaker for motor protection, shunt trip").product?.id).isEqualTo(right.id)
    }

    @Test
    fun `a part number that is nearly right outweighs ordinary words`() {
        product("moulded case circuit breaker four pole", "XX99999", { it }, "poles" to 4)
        val right = product("NSX", "C25B3TM250", { it }, "poles" to 4)
        assertThat(match("poles" to 4, description = "moulded case circuit breaker four pole C25B3TM25").product?.id).isEqualTo(right.id)
    }

    @Test
    fun `a model named in the line outweighs a rival that shares more of its numbers`() {
        product("NZM compact breaker", "NZMB1-4", { it }, "poles" to 4, "rated_current_a" to 100, "breaking_capacity_ka" to 25)
        val right = product("NSX100F moulded case breaker", "C10F4TM", { it }, "poles" to 4, "rated_current_a" to 100, "breaking_capacity_ka" to 36)
        assertThat(match("poles" to 4, "breaking_capacity_ka" to 25, description = "NSX100F MCCB, 4 poles, 80 A, 25 kA").product?.id).isEqualTo(right.id)
    }

    @Test
    fun `variants of one product take one place, and different products keep theirs`() {
        (1..4).forEach { product("NSX breaker", "C25B3TM25$it", { p -> p }, "poles" to 4) }
        product("NSX breaker", "ZZ-1000-9", { it }, "poles" to 4)
        val result = match("poles" to 4, description = "nsx breaker")
        assertThat((listOf(result.product!!.mpn) + result.others().filter { it["relaxations"].isEmpty }.map { it["mpn"].asText() }).map { it!!.take(3) }.toSet()).containsExactlyInAnyOrder("C25", "ZZ-")
    }

    @Test
    fun `meaning finds what shares no word, and a vector is made once`() {
        product("enclosure heater", "poles" to 4)
        val right = product("anti-condensation element", "poles" to 4)
        meaning = { if ("condensation" in it || "moisture" in it) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f) }

        assertThat(match("poles" to 4, description = "moisture prevention").product?.id).isEqualTo(right.id)
        val made = embedded.size
        match("poles" to 4, description = "moisture prevention")
        assertThat(embedded.size - made).describedAs("only the two lines' own texts, no product").isEqualTo(2)
    }

    @Test
    fun `without the embedding server the words still decide, and search signs are only text`() {
        val right = product("cable gland brass", "poles" to 4)
        product("steel gland", "poles" to 4)
        meaning = { throw java.io.IOException("down") }
        assertThat(match("poles" to 4, description = "brass & ! ( | 'gland' :* \\ <->").product?.id).isEqualTo(right.id)
    }

    @Test
    fun `fusion rewards agreement between the rankings`() {
        val fused = ProductRetriever.fuse(listOf(listOf(1L, 2L, 3L), listOf(4L, 2L, 5L)))
        assertThat(fused.maxBy { it.value }.key).isEqualTo(2L)
    }

    // ------------------------------------------------------- choosing among equals (M3)

    private fun three(): List<Product> = listOf("alpha breaker", "beta breaker", "gamma breaker").map { product(it, "poles" to 4) }

    private fun ranking(vararg ids: Long, abstain: Boolean = false) =
        """{"lines":[{"line":1,"ranking":[${ids.joinToString { """{"id":$it,"reason":"fits because of its poles"}""" }}],"abstain":$abstain}]}"""

    @Test
    fun `the model orders products that comply, and its sentence is kept for display`() {
        val (alpha, _, gamma) = three()
        model = { ranking(gamma.id, alpha.id) }
        val result = match("poles" to 4, description = "breaker")
        assertThat(result.product?.id).isEqualTo(gamma.id)
        assertThat(result.others().first()["productId"].asLong()).isEqualTo(alpha.id)
        assertThat(result.status to result.explanation).isEqualTo("matched" to "fits because of its poles")
    }

    @Test
    fun `a product that was not offered is refused, asked about once more, and never appears`() {
        val offered = three().map { it.id }
        val outside = product("wrong poles", "poles" to 3)
        model = { ranking(outside.id, 999_999_999L) }
        val result = match("poles" to 4, description = "breaker")
        assertThat(asked).hasSize(2)
        assertThat(asked[1]).contains("could not be used")
        assertThat(result.product?.id).isIn(offered)
        assertThat(result.rerankFailed).isTrue()
        assertThat(result.explanation).isNull()
        assertThat(result.status).describedAs("it complies whoever ordered it").isEqualTo("matched")
    }

    @Test
    fun `a second, proper answer is used`() {
        val (_, beta, _) = three()
        model = { if (asked.size == 1) "Sure! Here you go" else ranking(beta.id) }
        assertThat(match("poles" to 4, description = "breaker").let { it.product?.id to it.rerankFailed }).isEqualTo(beta.id to false)
    }

    @Test
    fun `when the model would stand behind none, a person decides`() {
        three()
        model = { ranking(abstain = true) }
        assertThat(match("poles" to 4, description = "breaker").let { it.status to it.reason }).isEqualTo("partial" to "no_confident_choice")
    }

    @Test
    fun `the model cannot lift a product over one that fails less, and sees no price`() {
        val right = product("dull", "poles" to 4, "mounting" to "din rail", "price" to 12.5)
        val other = product("splendid", "poles" to 4, "mounting" to "din rail")
        val lesser = product("splendid breaker", "poles" to 4)
        prices.save(ProductPrice(productId = right.id, price = BigDecimal("77.35"), currency = "JOD"))
        model = { ranking(lesser.id) }
        val result = match("poles" to 4, "mounting" to "din rail", description = "splendid breaker din")
        assertThat(result.product?.id).isIn(right.id, other.id)
        assertThat(asked.joinToString()).doesNotContain("77.35", "12.5", "price", lesser.id.toString() + " |")
    }

    @Test
    fun `one candidate needs no model`() {
        product("only", "poles" to 4)
        assertThat(match("poles" to 4).status).isEqualTo("matched")
        assertThat(asked).isEmpty()
    }

    // -------------------------------------------------- what kind of product (M0)

    private fun reading(confidence: Double) = """{"class_guess":{"system":"local","code":"x","confidence":$confidence},"attributes":[]}"""

    @Test
    fun `a line without a class is scoped by a model choosing among the catalog's own classes`() {
        val right = product("moulded breaker", "poles" to 4)
        var offered = emptyList<String>()
        classChoice = { offered = it; it.indexOf(mccb.name) }
        val result = match("poles" to 4, description = "moulded breaker for a panel", productClass = null)
        assertThat(result.let { it.product?.id to it.status }).isEqualTo(right.id to "matched")
        assertThat(offered).contains(mccb.name).hasSizeLessThanOrEqualTo(10)
    }

    @Test
    fun `when no class fits, the whole catalog is searched and nothing is called matched`() {
        val right = product("moulded breaker", "poles" to 4)
        val result = match("poles" to 4, description = "moulded breaker", productClass = null, contract = null)
        assertThat(result.product?.id).isEqualTo(right.id)
        // The name is this one product's, so it counts as named; a looser line does not.
        val loose = match("poles" to 4, description = "some moulded thing", productClass = null)
        assertThat(loose.let { Triple(it.product?.id, it.status, it.reason) }).isEqualTo(Triple(right.id, "partial", "class_uncertain"))
        val nothing = match(description = "some moulded thing", productClass = null)
        assertThat(nothing.let { Triple(it.product, it.status, it.others().size) }).isEqualTo(Triple(null, "not_found", 1))
    }

    @Test
    fun `an unsure reading is put to the model, a sure or reviewed one is not`() {
        val other = classes.save(ProductClass(name = "Contactor-${UUID.randomUUID()}"))
        product("moulded breaker", "poles" to 4)
        val contactor = products.save(Product(supplier = supplier, productClass = other, name = "moulded contactor", source = "upload", attributes = """{"poles":4}"""))
        var questions = 0
        classChoice = { questions++; it.indexOf(other.name) }

        assertThat(match("poles" to 4, description = "moulded item", contract = reading(0.9)).product?.name).isEqualTo("moulded breaker")
        assertThat(questions).isZero()
        val unsure = match("poles" to 4, description = "moulded contactor item", contract = reading(0.4))
        assertThat(questions).isEqualTo(1)
        assertThat(unsure.product?.id).isEqualTo(contactor.id)
    }

    @Test
    fun `a name a person confirmed decides without a model, a machine's does not`() {
        val right = product("NSX", "poles" to 4)
        aliases.save(ClassAlias(alias = "power switch", classId = mccb.id, source = ClassAlias.Source.HUMAN, confidence = 1f))
        aliases.save(ClassAlias(alias = "blue thing", classId = mccb.id, supplierId = supplier.id, source = ClassAlias.Source.SELECTED, confidence = 0.9f))
        assertThat(match("poles" to 4, description = "Power-switch, 4 poles", productClass = null).let { it.product?.id to it.status }).isEqualTo(right.id to "matched")
        assertThat(match("poles" to 4, description = "a blue thing", productClass = null).reason).isEqualTo("class_uncertain")
    }

    // ------------------------------------------------------------------ rules (§6.6)

    private val ruleService by lazy { MatchRuleService(rules, classes, AuditLog(audit)) }
    private fun rule(type: String, predicate: String = "{}", scope: String = "global", ref: String? = null, priority: Int = 100, onlyFor: Long? = null) =
        ruleService.create(RuleDraft(scope, ref, type, predicate, "because", priority), tender.userId, onlyFor = onlyFor)
    private fun of(field: String, vararg values: String) = """{"field":"$field","op":"in","value":[${values.joinToString { "\"$it\"" }}]}"""
    private fun MatchResult.applied() = json.readTree(rulesApplied).map { it["type"].asText() }

    @Test
    fun `a make excluded for one client is never shown to that client, and still is to others`() {
        val abb = product("breaker one", "brand" to "ABB", "poles" to 4)
        val other = product("breaker two", "brand" to "Eaton", "poles" to 4)
        rule("exclude", """{"product":${of("brand", "abb")}}""", "client", "Amman Water Co.")
        assertThat(match("poles" to 4, description = "breaker one").product?.id).isEqualTo(abb.id)

        tender = tenders.save(tender.copy(clientRef = "amman water co"))
        val result = match("poles" to 4, description = "breaker one please")
        assertThat(result.product?.id).isEqualTo(other.id)
        assertThat(result.others().map { it["productId"].asLong() }).doesNotContain(abb.id)
        assertThat(json.readTree(result.rulesApplied).single().let { it["effect"].asText() to it["version"].asInt() }).isEqualTo("Ruled out 1 product(s)" to 1)
        assertThat(match("poles" to 4, description = "breaker one").product?.id).describedAs("even when the line names it").isEqualTo(other.id)
        assertThat(engine.ruledOut(result.line.copy(tender = tender), listOf(abb.id, other.id))).containsExactly(abb.id)
    }

    @Test
    fun `what a rule requires has to be stated, and unknown is not enough`() {
        product("silent", "poles" to 4)
        product("elsewhere", "poles" to 4, "origin" to "China")
        rule("require", """{"product":${of("origin", "Germany", "France")}}""", "consultant", "Dar")
        tender = tenders.save(tender.copy(consultant = "DAR"))
        val none = match("poles" to 4)
        assertThat(none.let { Triple(it.product, it.reason, it.others().size) }).isEqualTo(Triple(null, "ruled_out", 0))
        assertThat(json.readTree(none.rulesApplied).single()["effect"].asText()).isEqualTo("Ruled out 2 product(s), 1 of them because the catalog does not say")
        val german = product("european", "poles" to 4, "origin" to "germany")
        assertThat(match("poles" to 4).product?.id).isEqualTo(german.id)
    }

    @Test
    fun `a preference leads among equals, over the model too, and never lifts a product that complies less`() {
        val plain = product("breaker with shunt trip", "poles" to 4, "brand" to "ABB")
        val liked = product("other thing", "poles" to 4, "brand" to "Eaton")
        val wrong = product("wrong poles", "poles" to 3, "brand" to "Lovato")
        model = { ranking(plain.id) }
        rule("prefer", """{"product":${of("brand", "Lovato")}}""", priority = 1)
        val before = match("poles" to 4, description = "breaker with shunt trip for a panel")
        assertThat(before.product?.id).isEqualTo(plain.id)
        assertThat(before.applied()).isEmpty()

        rule("prefer", scope = "principal", ref = "eaton")
        val result = match("poles" to 4, description = "breaker with shunt trip for a panel")
        assertThat(result.product?.id).isEqualTo(liked.id)
        assertThat(result.applied()).containsExactly("prefer")
        assertThat(result.product?.id).describedAs("preferred first of all, and has the wrong poles").isNotEqualTo(wrong.id)
    }

    @Test
    fun `an accessory is added when the line and the product call for it, and one nobody offers is said so`() {
        product("breaker", "poles" to 4, "brand" to "ABB")
        val handle = product("rotary handle", "RH-100", { it.copy(productClass = null) })
        val door = """"when":{"field":"text","op":"contains","value":"door mounted"}"""
        rule("accessory_bundle", """{$door,"accessory":{"mpn":"rh-100"}}""")
        rule("accessory_bundle", """{$door,"accessory":{"mpn":"XX-9"}}""")
        val result = match("poles" to 4, description = "MCCB, door-mounted, 4 poles")
        assertThat(json.readTree(result.accessories).map { it["mpn"].asText() to it["productId"].let { n -> if (n.isNull) null else n.asLong() } }).containsExactly("rh-100" to handle.id, "XX-9" to null)
        assertThat(match("poles" to 4, description = "MCCB on din rail").accessories).isEqualTo("[]")
        assertThat(match("poles" to 4, description = "outdoor mounted MCCB").accessories).describedAs("whole words only").isEqualTo("[]")
    }

    @Test
    fun `a consultant who forbids substitutes keeps a line to the make it mentions`() {
        product("breaker a", "poles" to 4, "brand" to "ABB")
        val eaton = product("breaker b", "poles" to 4, "brand" to "Eaton Electric")
        fun line(vararg makes: String) = """{"brand_mentions":[${makes.joinToString { """{"brand":"$it","equal_allowed":true}""" }}]}"""
        tender = tenders.save(tender.copy(consultant = "Dar"))
        rule("equal_forbidden", scope = "consultant", ref = "dar")
        val kept = match("poles" to 4, contract = line("Eaton"))
        assertThat(kept.product?.id).isEqualTo(eaton.id)
        assertThat(kept.verdict("brand")).isEqualTo("COMPLIANT")
        assertThat(match("poles" to 4, contract = line("Siemens")).reason).isEqualTo("brand_not_carried")
        assertThat(match("poles" to 4, contract = line("Siemens", "Eaton")).let { it.product?.id to it.others().size }).isEqualTo(eaton.id to 0)
        assertThat(match("poles" to 4, contract = line()).product).describedAs("no make mentioned, none kept to").isNotNull()

        rule("equal_allowed", priority = 1)
        assertThat(match("poles" to 4, contract = line("Siemens")).status).isEqualTo("matched")
    }

    @Test
    fun `rules can be limited to a class or to one user, switched off, and are kept in the audit trail`() {
        val abb = product("one breaker", "poles" to 4, "brand" to "ABB")
        val stranger = users.save(AppUser(username = "s-${UUID.randomUUID()}", passwordHash = "x"))
        val conditions = """{"product":${of("brand", "ABB")}}"""
        rule("exclude", conditions, onlyFor = stranger.id)
        val elsewhere = classes.save(ProductClass(name = "Pump-${UUID.randomUUID()}"))
        rule("exclude", conditions, "class", elsewhere.name)
        assertThat(match("poles" to 4).product?.id).isEqualTo(abb.id)

        val r = rule("exclude", conditions, "class", mccb.name)
        assertThat(match("poles" to 4).reason).isEqualTo("ruled_out")
        assertThat(ruleService.setActive(r.id, false, tender.userId).version).isEqualTo(2)
        assertThat(match("poles" to 4).product?.id).isEqualTo(abb.id)

        em.flush()
        assertThat(audit.findByEntityAndEntityIdOrderByIdDesc("match_rule", r.id).map { it.action }).containsExactly("rule_switched_off", "rule_created")
        assertThatThrownBy { jdbc.update("UPDATE audit_event SET action = 'x' WHERE entity_id = ?", r.id) }.hasMessageContaining("cannot be changed or deleted")
    }

    // ------------------------------------------------- corrections and what they teach (§6.8)

    private val aliasService by lazy { MatchAliasService(phrases, AuditLog(audit)) }
    private val correcting by lazy { CorrectionService(lines, products, tenderSuppliers, results, decisions, corrections, rules, ruleService, aliasService, engine, AuditLog(audit)) }

    /** A finished tender of a new user, for the supplier of this test. */
    private fun newTender(client: String? = null, owner: Long = users.save(AppUser(username = "n-${UUID.randomUUID()}", passwordHash = "x")).id): Tender {
        tender = tenders.save(Tender(userId = owner, filename = "t", fileType = "pdf", status = "done", clientRef = client))
        tenderSuppliers.save(TenderSupplier(id = TenderSupplierId(tender.id, supplier.id), tender = tender, supplier = supplier))
        em.flush()
        return tender
    }

    private fun choose(on: MatchResult, product: Product, scope: String, reason: String? = "preference", text: String? = null, admin: Boolean = false): DecisionResult =
        correcting.decide(on.line.tender, on.line.id, DecisionRequest(productId = product.id, reason = reason, learnScope = scope, aliasText = text), on.line.tender.userId, admin).also { em.flush() }

    @Test
    fun `a synonym taught in one tender changes the next one, for somebody else, until it is switched off`() {
        val first = product("board breaker standard", "poles" to 4)
        val usual = product("X200 compact", "poles" to 4)
        newTender()
        val before = match("poles" to 4, description = "usual board breaker, 4 poles")
        assertThat(before.product?.id).isEqualTo(first.id)
        val learned = choose(before, usual, "alias_global", text = "Usual board-breaker", admin = true).learned!!
        assertThat(learned.status).isEqualTo("applied")

        newTender()
        val after = match("poles" to 4, description = "3.7 the USUAL board breaker for the roof")
        assertThat(after.let { listOf(it.product?.id, it.matchType, it.status) }).containsExactly(usual.id, "exact", "matched")
        assertThat(match("poles" to 3, description = "usual board breaker").let { it.product?.id to it.reason }).describedAs("still checked").isEqualTo(usual.id to "named_product_deviates")

        aliasService.setStatus(learned.id, "off", tender.userId)
        assertThat(match("poles" to 4, description = "the usual board breaker for the roof").product?.id).isEqualTo(first.id)
    }

    @Test
    fun `an ordinary user's synonym waits for an admin, and a second meaning never replaces the first by itself`() {
        product("board breaker standard", "poles" to 4)
        val (usual, rival) = product("X200", "poles" to 4) to product("Y300", "poles" to 4)
        newTender()
        val line = match("poles" to 4, description = "usual board breaker")
        val asked = choose(line, usual, "alias_global").learned!!
        assertThat(asked.status).isEqualTo("pending")
        assertThat(match("poles" to 4, description = "usual board breaker").product?.id).isNotEqualTo(usual.id)
        aliasService.setStatus(asked.id, "active", tender.userId)
        assertThat(match("poles" to 4, description = "usual board breaker").product?.id).isEqualTo(usual.id)

        val other = choose(match("poles" to 4, description = "usual board breaker"), rival, "alias_global", admin = true).learned!!
        assertThat(other.status).isEqualTo("conflict")
        assertThat(match("poles" to 4, description = "usual board breaker").product?.id).isEqualTo(usual.id)
        aliasService.setStatus(other.id, "active", tender.userId)
        em.flush()
        assertThat(phrases.findById(asked.id).get().let { it.status to it.version }).isEqualTo("off" to 3)
        assertThat(match("poles" to 4, description = "usual board breaker").product?.id).isEqualTo(rival.id)
    }

    @Test
    fun `always for this client reaches that client's next tender and no other, and only this user's`() {
        val first = product("board breaker standard", "poles" to 4)
        val liked = product("X200 compact", "poles" to 4)
        val me = newTender("Amman Water").userId
        val learned = choose(match("poles" to 4, description = "Board breaker, 4P"), liked, "client").learned!!
        assertThat(learned.status).isEqualTo("applied")

        fun next(client: String?, owner: Long) = newTender(client, owner).let { match("poles" to 4, description = "board breaker 4p").product?.id }
        assertThat(next("AMMAN WATER", me)).isEqualTo(liked.id)
        assertThat(next("Somebody else", me)).isEqualTo(first.id)
        val stranger = users.save(AppUser(username = "s-${UUID.randomUUID()}", passwordHash = "x")).id
        assertThat(next("Amman Water", stranger)).isEqualTo(first.id)
        ruleService.share(learned.id, me)
        assertThat(next("Amman Water", stranger)).isEqualTo(liked.id)
    }

    @Test
    fun `only this tender covers its other lines with the same words, and a changed mind replaces the first`() {
        val first = product("board breaker standard", "poles" to 4)
        val (one, two) = product("X200", "poles" to 4) to product("Y300", "poles" to 4)
        newTender()
        val twin = match("poles" to 4, description = "Board breaker")
        val line = match("poles" to 4, description = "board breaker")
        choose(line, one, "tender")
        assertThat(results.findByLineId(twin.line.id)?.product?.id).isEqualTo(one.id)
        choose(results.findByLineId(line.line.id)!!, two, "tender")
        assertThat(results.findByLineId(twin.line.id)?.product?.id).isEqualTo(two.id)
        assertThat(rules.findByActiveTrue().filter { it.scopeRef == tender.id.toString() }).hasSize(1)
        newTender()
        assertThat(match("poles" to 4, description = "board breaker").product?.id).isEqualTo(first.id)
    }

    @Test
    fun `a choice that complies less stands for its line, and the user is told it will not carry over`() {
        val right = product("board breaker", "poles" to 4)
        val wrong = product("X200", "poles" to 3)
        newTender("C")
        val line = match("poles" to 4, description = "breaker for the board")
        val result = choose(line, wrong, "client", "other")
        assertThat(result.verdict?.lineVerdict).isEqualTo(Answer.DEVIATION)
        assertThat(result.learned!!.let { it.status to it.message }).isEqualTo("no_effect" to "Remembered, but the next match still suggests board breaker, because it meets more of what the line asks for.")
        assertThat(decisions.findByLineId(line.line.id)?.productId).isEqualTo(wrong.id)
        assertThat(results.findByLineId(line.line.id)?.product?.id).describedAs("the suggestion stays the system's").isEqualTo(right.id)
        correcting.undo(tender, line.line.id, tender.userId)
        em.clear()
        assertThat(decisions.findByLineId(line.line.id)).isNull()
    }

    @Test
    fun `the wrong kind of product teaches the kind, although the reading was sure`() {
        val pump = classes.save(ProductClass(name = "Pump-${UUID.randomUUID()}"))
        val right = products.save(Product(supplier = supplier, productClass = pump, name = "jockey unit", source = "upload", attributes = """{"poles":4}"""))
        product("jockey breaker", "poles" to 4)
        newTender()
        choose(match("poles" to 4, description = "jockey set for fire line", contract = reading(0.95)), right, "alias_global", "wrong_class", "jockey set", admin = true)
        newTender()
        assertThat(match("poles" to 4, description = "Jockey set, roof", contract = reading(0.95)).product?.id).isEqualTo(right.id)
    }

    @Test
    fun `every correction is kept with what was passed over, and price teaches nothing about the match`() {
        val first = product("board breaker standard", "poles" to 4)
        val (second, third) = product("board breaker X", "poles" to 4) to product("breaker Y", "poles" to 4)
        newTender()
        val line = match("poles" to 4, description = "board breaker standard type")
        assertThatThrownBy { choose(line, second, "none", reason = null) }.hasMessageContaining("Say why")
        assertThatThrownBy { choose(line, second, "alias_global", "price") }.hasMessageContaining("cannot be learned from price")
        assertThatThrownBy { choose(line, second, "client") }.hasMessageContaining("which client")
        assertThatThrownBy { choose(line, second, "alias_global", text = "breaker") }.hasMessageContaining("at least two words")
        assertThatThrownBy { choose(line, second, "alias_global", text = "garden hose") }.hasMessageContaining("words from this line")

        choose(line, second, "none", "price")
        val kept = corrections.findByLineIdOrderById(line.line.id).single()
        assertThat(kept.let { listOf(it.suggestedProductId, it.chosenProductId, it.relevance) }).containsExactly(first.id, second.id, false)
        assertThat(kept.rejectedProductIds.toSet()).isEqualTo(setOf(first.id, third.id))
        assertThat(json.readTree(kept.lineContext)["attributes"]["poles"].asInt()).isEqualTo(4)

        val agreed = match("poles" to 4, description = "board breaker standard thing")
        choose(agreed, first, "none", reason = null)
        assertThat(corrections.findByLineIdOrderById(agreed.line.id)).describedAs("agreeing is not a correction").isEmpty()
        val elsewhere = products.save(Product(supplier = suppliers.save(Supplier(name = "E-${UUID.randomUUID()}")), name = "z", source = "upload"))
        assertThatThrownBy { choose(agreed, elsewhere, "none") }.hasMessageContaining("not found")
    }

    // ------------------------------------------------------- confidence and routes (M5)

    @Test
    fun `a clear match is suggested, close rivals and a model that disagrees are for a person`() {
        val breaker = product("breaker with shunt trip", "poles" to 4)
        val sure = match("poles" to 4, description = "breaker with a shunt trip")
        assertThat(sure.route).isEqualTo("auto_suggested")
        assertThat(json.readTree(sure.confidenceSignals).let { it["margin"].asDouble() to it["rerank"].isNull }).isEqualTo(1.0 to true)

        val rival = product("breaker with shunt trip", "ZZ-77-1", { it }, "poles" to 4)
        val close = match("poles" to 4, description = "a breaker with a shunt trip")
        assertThat(close.let { it.status to it.route }).isEqualTo("matched" to "needs_review")
        val other = if (close.product?.id == breaker.id) rival else breaker
        newTender()
        model = { ranking(other.id) }
        val disagreed = match("poles" to 4, description = "a breaker with a shunt trip")
        assertThat(json.readTree(disagreed.confidenceSignals)["rerank"].asDouble()).isEqualTo(0.5)
        newTender()
        model = { ranking(close.product!!.id) }
        assertThat(match("poles" to 4, description = "a breaker with a shunt trip").confidence).isGreaterThan(disagreed.confidence)
    }

    @Test
    fun `an accessory nobody offers, or an unconfirmed value, is never waved through`() {
        product("breaker", "poles" to 4)
        assertThat(match("poles" to 4, "rated_current_a" to 63).route).isEqualTo("needs_review")
        assertThat(match("breaking_capacity_ka" to 25).route).isEqualTo("not_found")
        assertThat(match("poles" to 4, description = "any").route).isEqualTo("auto_suggested")
        rule("accessory_bundle", """{"accessory":{"mpn":"XX-9"}}""")
        assertThat(match("poles" to 4, description = "any").route).isEqualTo("needs_review")
    }

    @Test
    fun `what the system said is kept with the decision, also when the person decides twice`() {
        val first = product("board breaker standard", "poles" to 4)
        val (second, third) = product("X200", "poles" to 4) to product("Y300", "poles" to 4)
        newTender()
        val line = match("poles" to 4, description = "board breaker standard")
        choose(line, second, "tender")
        choose(line, third, "none", "attr_mismatch")
        assertThat(decisions.findByLineId(line.line.id)!!.let { listOf(it.suggestedProductId, it.confidence, it.overturned) }).containsExactly(first.id, line.confidence, true)
        choose(line, second, "none", "availability")
        assertThat(decisions.findByLineId(line.line.id)!!.overturned).describedAs("out of stock is not a wrong match").isFalse()
    }

    @Test
    fun `only green lines are accepted together, once each`() {
        product("board breaker", "poles" to 4)
        newTender()
        val green = match("poles" to 4, description = "the board breaker")
        val yellow = match("poles" to 4, "rated_current_a" to 63, description = "the board breaker")
        val doubtful = match("poles" to 4, description = "a board breaker").line.let { lines.save(it.copy(needsReview = true)) }
        em.flush(); em.clear()
        val all = listOf(green.line.id, yellow.line.id, doubtful.id)
        assertThat(correcting.acceptSuggested(tender, all, tender.userId)).isEqualTo(1)
        assertThat(correcting.acceptSuggested(tender, all, tender.userId)).isZero()
        assertThat(decisions.findByTenderId(tender.id).single().let { listOf(it.lineId, it.route, it.overturned) }).containsExactly(green.line.id, "auto_suggested", false)
        assertThat(corrections.findAll().count { it.lineId in all }).isZero()
        assertThat(corrections.countByReason()).isNotNull()
    }

    // -------------------------------------------------------------------- the index

    @Test
    fun `a reviewer's correction and a later change of the product both reach the next match`() {
        val p = product("p", "poles" to 3)
        assertThat(match("poles" to 4).product).isNull()

        val def = defs.findByProductClassId(mccb.id).single { it.name == "poles" }
        attributes.save(ProductAttribute(productId = p.id, attrDefId = def.id, valueNum = BigDecimal(4), valueCanonical = BigDecimal(4), provenance = Provenance.HUMAN))
        val corrected = match("poles" to 4)
        assertThat(corrected.product?.id).isEqualTo(p.id)
        assertThat(json.readTree(corrected.attributeVerdicts)[0]["offered"].asText()).describedAs("shows what was compared").isEqualTo("4")

        products.save(p.copy(attributes = """{"poles":3,"mounting":"DIN rail"}"""))
        assertThat(match("poles" to 4, "mounting" to "din rail").status).isEqualTo("matched")
        assertThat(index.refresh(tender.tenantId, listOf(supplier.id), listOf(mccb.id))).describedAs("nothing changed since").isZero()
    }

    @Test
    fun `matching again replaces the result, and values cannot break out of the query`() {
        product("p", "mounting" to "x'; DROP TABLE product; --")
        val first = match("mounting" to "x'; DROP TABLE product; --")
        assertThat(first.status).isEqualTo("matched")
        engine.matchTender(tender, listOf(supplier.id))
        assertThat(results.findByLineId(first.line.id)?.id).isEqualTo(first.id)
    }

    // -------------------------------------------------------------------- one value, one meaning

    @Test
    fun `sizes 0, 00 and 000 are three sizes`() {
        val sizes = listOf("0", "00", "000").associateWith { product("size $it", "mounting" to it, "poles" to 3) }
        sizes.forEach { (size, p) ->
            val result = match("mounting" to size, "poles" to 3)
            assertThat(result.product?.id).describedAs(size).isEqualTo(p.id)
            assertThat(result.status).isEqualTo("matched")
            assertThat(result.others()).hasSize(2).allSatisfy { other ->
                assertThat(other["attributeVerdicts"].single { it["attr"].asText() == "mounting" }["verdict"].asText()).isEqualTo("DEVIATION")
            }
        }
        assertThat(match("mounting" to 0, "poles" to 3).product?.id).describedAs("0 read as a number").isEqualTo(sizes.getValue("0").id)
    }

    @Test
    fun `a third of a horsepower is found however the catalog rounds it, and a sixth is another motor`() {
        define("power_hp", "numeric")
        product("sixth", "power_hp" to 0.166)
        val third = product("third", "power_hp" to 0.33)
        assertThat(match("power_hp" to 0.3333).let { it.status to it.product?.id }).isEqualTo("matched" to third.id)
        assertThat(match("power_hp" to 0.1667).product?.name).isEqualTo("sixth")
    }

    @Test
    fun `a motor turns at about the speed asked for, not at any higher one`() {
        define("nameplate_rpm", "numeric", "gte")
        product("two pole", "nameplate_rpm" to 3520)
        product("six pole", "nameplate_rpm" to 1140)
        assertThat(match("nameplate_rpm" to 1750).product).isNull()
        val four = product("four pole", "nameplate_rpm" to 1765)
        val result = match("nameplate_rpm" to 1750)
        assertThat(result.status to result.product?.id).isEqualTo("matched" to four.id)
        // The speed of the field, as many tenders give it: the motor itself runs up to a twentieth slower.
        assertThat(match("nameplate_rpm" to 1800).product?.id).isEqualTo(four.id)
        assertThat(match("nameplate_rpm" to 1200).product?.name).isEqualTo("six pole")
        assertThat(match("nameplate_rpm" to 1500).product).isNull()
    }

    @Test
    fun `a speed reducer turns at about the speed asked for, not at any lower one`() {
        val reducer = classes.save(ProductClass(name = "${mccb.name} Speed Reducer"))
        defs.save(AttributeDef(productClass = reducer, name = "output_rpm", label = "output_rpm", datatype = "numeric", matchOp = "lte"))
        fun reducer(name: String, rpm: Int) = product(name, null, { it.copy(productClass = reducer) }, "output_rpm" to rpm)
        reducer("slow", 15)
        assertThat(match("output_rpm" to 100, productClass = reducer).product).isNull()
        val close = reducer("close", 97)
        val result = match("output_rpm" to 100, productClass = reducer)
        assertThat(result.status to result.product?.id).isEqualTo("matched" to close.id)
        // The tender's own "max." still decides.
        assertThat(match("output_rpm" to 20, productClass = reducer, contract = """{"attributes":[{"name":"output_rpm","comparator":"lte"}]}""").product?.name).isEqualTo("slow")
    }

    private fun opOf(name: String, className: String, defined: String = "gte", value: Any = 20, comparator: String? = null) = Requirement.of(mapOf(name to value),
        comparator?.let { json.readTree("""{"attributes":[{"name":"$name","comparator":"$it"}]}""") },
        mapOf(name to AttributeDef(productClass = ProductClass(name = className), name = name, label = name, datatype = "numeric", matchOp = defined))).single().op

    @Test
    fun `a size has to fit in any class, and what may be more or less stays so`() {
        listOf("outside_length_in" to "V-Belt", "outside_dia_mm" to "Ball Bearing", "pitch_length_mm" to "Timing Belt", "width_in" to "Anything New", "dn_size" to "Gate Valve", "gear_ratio" to "Reducer",
            "number_of_teeth" to "Sprocket", "cores" to "Power Cable", "cross_section_mm2" to "Power Cable", "capacitance_uf" to "Capacitor", "frequency_hz" to "Pump",
            "amps_a" to "Class T Fuse", "rated_current_a" to "MCCB", "current_rating" to "Moulded Case Circuit Breaker", "trip_current_a" to "Panel").forEach { (n, c) ->
            assertThat(opOf(n, c)).describedAs("$n of $c").isEqualTo("fits"); assertThat(opOf(n, c, "lte")).describedAs("$n of $c").isEqualTo("fits") }
        listOf("speed_rpm" to "Centrifugal Pump", "speed_rpm" to "Induction Machine", "rated_speed_rpm" to "Axial Fan").forEach { (n, c) -> assertThat(opOf(n, c)).describedAs("$n of $c").isEqualTo("near") }
        listOf("rated_current_a" to "Contactor", "amps_a" to "Fuse Block", "breaking_capacity_ka" to "MCCB", "interrupting_rating_ka" to "Fuse", "max_bore_dia_in" to "Pulley", "current_range_max_a" to "Overload Relay",
            "torque_in_lb" to "Motor", "dyn_radial_load_cap_n" to "Bearing", "power_hp" to "Motor", "voltage_v" to "Fuse", "flow_m3h" to "Pump", "head_m" to "Pump", "max_ambient_temp_c" to "Motor",
            "hp_1_phase_115v" to "Starter", "no_of_nc_aux_contacts" to "Contactor", "cfm_at_60_psi" to "Vibrator", "max_parallel_misalignment_in" to "Coupling").forEach { (n, c) -> assertThat(opOf(n, c)).describedAs("$n of $c").isEqualTo("gte") }
        // The tender's own words come first, and a class that already asks for exactly this is left alone.
        assertThat(listOf("gte", "lte", "approx").map { opOf("width_in", "Belt", comparator = it) }).containsExactly("gte", "lte", "near")
        assertThat(opOf("width_in", "Belt", "eq")).isEqualTo("eq")
    }

    @Test
    fun `a fuse of another current is not the fuse asked for`() {
        val fuse = classes.save(ProductClass(name = "${mccb.name} Fuse"))
        listOf("amps_a", "voltage_v").forEach { defs.save(AttributeDef(productClass = fuse, name = it, label = it, datatype = "numeric", matchOp = "gte")) }
        fun fuse(name: String, amps: Double) = product(name, null, { it.copy(productClass = fuse) }, "amps_a" to amps, "voltage_v" to 600)
        fuse("sixty", 60.0)
        val other = match("amps_a" to 17.5, "voltage_v" to 250, productClass = fuse)
        assertThat(other.status to other.verdict("amps_a")).isEqualTo("partial" to "DEVIATION")
        val right = fuse("right", 17.5)
        assertThat(match("amps_a" to 17.5, "voltage_v" to 250, productClass = fuse).let { it.status to it.product?.id }).isEqualTo("matched" to right.id)
    }

    @Test
    fun `among products that all meet it, the one just right comes first, whatever the words or a model say`() {
        define("power_kw", "numeric", "gte")
        val big = product("pump motor for pumps", "power_kw" to 90); val near = product("other", "power_kw" to 7.5)
        assertThat(match("power_kw" to 5.5, description = "motor for pumps, pump motor").product?.id).isEqualTo(near.id)
        val exact = product("third", "power_kw" to 5.5)
        model = { """{"lines":[{"line":1,"ranking":[${listOf(big, near, exact).joinToString { """{"id":${it.id},"reason":"r"}""" }}]}]}""" }
        assertThat(match("power_kw" to 5.5, description = "motor for pumps, pump motor").product?.id).isEqualTo(exact.id)
    }

    @Test
    fun `a wrong speed is a wrong value, and a speed the tender calls a minimum is one`() {
        define("nameplate_rpm", "numeric", "gte"); define("frame")
        product("fast", "nameplate_rpm" to 3520, "frame" to "56C", "poles" to 3)
        val wrong = match("nameplate_rpm" to 1750, "frame" to "56C", "poles" to 3)
        assertThat(wrong.status to wrong.verdict("nameplate_rpm")).isEqualTo("partial" to "DEVIATION")
        assertThat(wrong.results().getValue("nameplate_rpm")["cause"].asText()).isEqualTo("wrong_value")
        assertThat(wrong.results().getValue("nameplate_rpm")["required"].asText()).isEqualTo("1750")
        val least = match("nameplate_rpm" to 1750, "frame" to "56C", "poles" to 3, contract = """{"attributes":[{"name":"nameplate_rpm","comparator":"gte"}]}""")
        assertThat(least.status).isEqualTo("matched")
    }

    @Test
    fun `only a running speed is compared that way, a limit keeps its meaning`() {
        fun op(name: String, className: String, value: Any = 1750, defined: String = "gte") = Requirement.of(mapOf(name to value), null,
            mapOf(name to AttributeDef(productClass = ProductClass(name = className), name = name, label = name, datatype = "numeric", matchOp = defined))).single().op
        listOf("nameplate_rpm", "speed_rpm", "rated_speed_rpm", "rpm", "output_rpm").forEach { assertThat(op(it, "DC Gearmotor")).describedAs(it).isEqualTo("near") }
        assertThat(op("nameplate_rpm", "AC Gearmotor", defined = "eq")).isEqualTo("eq")
        listOf("Speed Reducer", "Worm Gearbox", "Gear Reducers").forEach { assertThat(op("output_rpm", it, 100, "lte")).describedAs(it).isEqualTo("near") }
        assertThat(op("output_speed_rpm", "Speed Reducer", 100, "lte")).isEqualTo("near")
        // What may be put into a reducer is a limit, and an accessory turns nothing.
        listOf("input_rpm" to "Speed Reducer", "rated_rpm" to "Speed Reducer", "max_output_rpm" to "Speed Reducer", "output_rpm" to "Speed Reducer Accessory").forEach { (n, c) -> assertThat(op(n, c)).describedAs("$n of $c").isEqualTo("gte") }
        assertThat(op("max_speed_rpm", "AC Motor")).isEqualTo("gte")
        assertThat(op("speeds", "AC Motor", 2)).isEqualTo("gte")
        listOf("max_speed_rpm" to "Rigid Shaft Coupling", "speed_rpm" to "Rigid Shaft Coupling", "hp_at_1750_rpm" to "Coupling Element", "rated_rpm" to "Grinding Wheel").forEach { (n, c) -> assertThat(op(n, c)).describedAs(n).isEqualTo("gte") }
        // Two speeds are two speeds, and a range is a range.
        assertThat(op("nameplate_rpm", "AC Motor", "1725/1140")).isEqualTo("eq")
        assertThat(op("nameplate_rpm", "AC Motor", "1000-1800")).isEqualTo("range_contains")
    }

    @Test
    fun `the properties a class uses are those its products state, a reviewer's included`() {
        val stated = product("a", "poles" to 4)
        jdbc.update("UPDATE product SET attributes = attributes || '{\"mounting\": null}' WHERE id = ?", stated.id.also { em.flush() })
        attributes.save(ProductAttribute(productId = stated.id, attrDefId = defs.findByProductClassId(mccb.id).single { it.name == "weight_kg" }.id, valueNum = BigDecimal(80), provenance = Provenance.HUMAN))
        em.flush()
        assertThat(classes.propertiesInUse(listOf(mccb.id)).map { it[0] to it[1] }).containsExactlyInAnyOrder(mccb.id to "poles", mccb.id to "weight_kg")
    }

    @Test
    fun `the property a phrase is a value of is found however it is written, the usual spelling first`() {
        product("a", "mounting" to "Plug-In"); product("b", "mounting" to "Plug-In"); product("c", "mounting" to "plug in", "poles" to 3); product("d", "certifications" to "plug-in unit")
        em.flush()
        assertThat(classes.propertiesStating(mccb.id, "plugin").map { it[0] to it[1] }).containsExactly("mounting" to "Plug-In", "mounting" to "plug in")
        assertThat(classes.propertiesStating(mccb.id, "drawout")).isEmpty()
    }

    /** A switch class holding the wrong thing, a starter class holding the right one, and a kit that only mentions the size. */
    private fun starters(): Product {
        val tag = UUID.randomUUID().toString().take(8)
        define("nema_rating")
        product("Manual Motor Switch", "poles" to 3, "nema_rating" to "3R")
        fun other(name: String, vararg specs: Pair<String, Any>) = classes.save(ProductClass(name = "$name-$tag")).let { c ->
            specs.forEach { (n, v) -> defs.save(AttributeDef(productClass = c, name = n, label = n, datatype = if (v is Int) "numeric" else "text", matchOp = "eq")) }
            products.save(Product(supplier = supplier, productClass = c, name = name, source = "upload", attributes = json.writeValueAsString(specs.toMap())))
        }
        other("Contact Kit", "compatible_size" to "M-0")
        return other("Manual Motor Starter", "nema_size" to "M-0", "number_of_poles" to 3, "phase" to 3, "enclosure" to "No Enclosure")
    }

    private val starterLine = arrayOf<Pair<String, Any>>("phase" to 3, "poles" to 3, "enclosure" to "open", "nema_rating" to "M-0")

    @Test
    fun `when nothing fits, a size only another class states leads there, and a person confirms it`() {
        val starter = starters()
        val result = match(*starterLine, description = "Manual motor starter, size M-0")

        assertThat(result.product?.id).isEqualTo(starter.id)
        assertThat(Triple(result.status, result.reason, result.route)).isEqualTo(Triple("partial", "class_uncertain", "needs_review"))
        assertThat(result.relaxations).containsExactly("enclosure")
        assertThat(listOf("nema_size", "number_of_poles", "phase").map { result.verdict(it) }).containsOnly("COMPLIANT")
        // Asked about the same product later, for a proposal or a document, the answer is the same.
        assertThat(json.readTree(json.writeValueAsString(engine.check(result.line, listOf(starter.id))[starter.id]!!.results))).isEqualTo(json.readTree(result.attributeVerdicts))
    }

    @Test
    fun `no other class is searched on weak evidence, or when a person chose the class`() {
        starters()
        assertThat(match("poles" to 5, "nema_rating" to "M-0", "weight_kg" to 10, "mounting" to "wall").status).describedAs("only the size fits").isEqualTo("not_found")
        assertThat(match("poles" to 5, "phase" to 3, "enclosure" to "No Enclosure").status).describedAs("nothing but words and numbers").isEqualTo("not_found")
        val line = lines.save(TenderLine(tender = tender, rawText = "x", description = "starter", productClass = mccb, attributes = json.writeValueAsString(starterLine.toMap()), reviewedAt = java.time.Instant.now()))
        em.flush(); engine.matchTender(tender, listOf(supplier.id)); em.flush()
        assertThat(results.findByLineId(line.id)!!.status).describedAs("chosen by a person").isEqualTo("not_found")
        product("Switch M-0", "poles" to 2, "nema_rating" to "M-0")
        assertThat(match(*starterLine).product?.name).describedAs("the size is known where the line was read").isNotEqualTo("Manual Motor Starter")
    }

    @Test
    fun `a kind may be named more exactly than it was asked for, and another kind may not`() {
        define("type"); define("bearing_type"); define("accessory_type"); define("material")
        product("rod end, female studded", "poles" to 3)
        product("rod end, female plain", "poles" to 3, "type" to "Female Plain")
        assertThat(match("poles" to 3, "type" to "male").status).isEqualTo("partial")
        val male = product("rod end, male plain", "poles" to 3, "type" to "Male Plain")
        val result = match("poles" to 3, "type" to "male")
        assertThat(result.status to result.product?.id).isEqualTo("matched" to male.id)
        // Asked for the exact one, a vaguer value does not confirm it.
        assertThat(match("poles" to 3, "type" to "male plain studded").status).isEqualTo("partial")

        // Each pair has a number of poles of its own, so that only its product can answer.
        var poles = 10
        fun answer(name: String, asked: String, offered: String): String {
            product("p", "poles" to ++poles, name to offered)
            return match("poles" to poles, name to asked).status
        }
        assertThat(answer("bearing_type", "double-sealed", "Double Sealed - Contact Seal")).describedAs("nothing shows what the rest means").isEqualTo("partial")
        product("p", "bearing_type" to "Single Sealed - Contact Seal")
        assertThat(answer("bearing_type", "double-sealed", "Double Sealed - Contact Seal")).isEqualTo("matched")
        assertThat(answer("bearing_type", "ball", "Ball on motor, needle on case")).isEqualTo("partial")
        assertThat(answer("bearing_type", "ball", "Ball and needle")).isEqualTo("partial")
        assertThat(answer("bearing_type", "split phase", "Split-Phase Start/Capacitor-Run")).isEqualTo("partial")
        assertThat(answer("bearing_type", "male", "Maleable iron")).isEqualTo("partial")
        assertThat(answer("accessory_type", "keypad", "Keypad cable")).isEqualTo("partial")
        assertThat(answer("material", "brass", "Brass plated steel")).isEqualTo("partial")
    }

    @Test
    fun `a longer name that is something else is never a full match, and is not called wrong either`() {
        define("conductor_type"); define("lamp_type")
        // Even with another kind beside it that ends the same way.
        product("p", "conductor_type" to "Silver Clad Aluminium"); product("p", "lamp_type" to "Halogen Ready")
        product("cable", "poles" to 4, "conductor_type" to "Copper Clad Aluminium"); product("lamp", "poles" to 5, "lamp_type" to "LED Ready"); product("alloy", "poles" to 6, "conductor_type" to "Copper Nickel")
        listOf(Triple(4, "conductor_type", "copper"), Triple(5, "lamp_type", "LED"), Triple(6, "conductor_type", "copper")).forEach { (poles, name, asked) ->
            val result = match("poles" to poles, name to asked)
            assertThat(result.status to result.verdict(name)).describedAs("$asked, $poles").isEqualTo("partial" to "UNVERIFIABLE")
        }
        val copper = product("real cable", "poles" to 4, "conductor_type" to "Copper")
        assertThat(match("poles" to 4, "conductor_type" to "copper").let { it.status to it.product?.id }).isEqualTo("matched" to copper.id)
    }

    /** Class RK1 fuses filed in a class of their own, and more of them among all fuses, which state the delay in other words. */
    private fun fuses(vararg general: Map<String, Any>): Pair<ProductClass, List<Product>> {
        val tag = UUID.randomUUID().toString().take(8)
        fun fuseClass(name: String, vararg specs: Pair<String, String>) = classes.save(ProductClass(name = "$name$tag")).also { c ->
            specs.forEach { (n, type) -> defs.save(AttributeDef(productClass = c, name = n, label = n, datatype = type, matchOp = if (type == "numeric") "gte" else "eq")) }
        }
        fun fuse(c: ProductClass, specs: Map<String, Any>) = products.save(Product(supplier = supplier, productClass = c, name = "Fuse", source = "upload", attributes = json.writeValueAsString(specs)))
        val rk1 = fuseClass("Class RK1 Fuse", "amps_a" to "numeric", "voltage_v" to "numeric", "fuse_class" to "text", "time_delay" to "bool")
        val all = fuseClass("Fuse", "amps_a" to "numeric", "voltage_v" to "numeric", "fuse_class" to "text", "fuse_action" to "text")
        fuse(rk1, mapOf("amps_a" to "15/100", "voltage_v" to 600, "fuse_class" to "RK1", "time_delay" to true))
        fuse(rk1, mapOf("amps_a" to 35, "voltage_v" to 250, "fuse_class" to "RK1", "time_delay" to true))
        return rk1 to general.map { fuse(all, it) }
    }

    private val fuseLine = arrayOf<Pair<String, Any>>("amps_a" to 35, "voltage_v" to 600, "fuse_class" to "RK1", "time_delay" to true)
    private val rightFuse = mapOf("amps_a" to 35, "voltage_v" to 600, "fuse_class" to "RK1", "fuse_action" to "Time-Delay")

    @Test
    fun `what a special class lacks is found in the general one, in that one's words`() {
        val (rk1, general) = fuses(rightFuse, rightFuse + ("fuse_action" to "Fast-Acting"), rightFuse + ("fuse_class" to "RK5"))
        val result = match(*fuseLine, productClass = rk1)

        assertThat(Triple(result.status, result.product?.id, result.reason)).isEqualTo(Triple("matched", general[0].id, null))
        assertThat(result.verdict("fuse_action")).isEqualTo("COMPLIANT")
        assertThat(json.readTree(json.writeValueAsString(engine.check(result.line, listOf(general[0].id))[general[0].id]!!.results))).isEqualTo(json.readTree(result.attributeVerdicts))
    }

    @Test
    fun `the general class is used only for the same special thing, when it fits better, and not against a person`() {
        val (rk1, general) = fuses(rightFuse - "fuse_class", rightFuse + ("fuse_class" to "RK5"))
        assertThat(match(*fuseLine, productClass = rk1).product?.id).describedAs("nothing says it is RK1").isNotIn(general.map { it.id })

        val (other, better) = fuses(rightFuse)
        val line = lines.save(TenderLine(tender = tender, rawText = "x", description = "fuse", productClass = other, attributes = json.writeValueAsString(fuseLine.toMap()), reviewedAt = java.time.Instant.now()))
        em.flush(); engine.matchTender(tender, listOf(supplier.id)); em.flush()
        assertThat(results.findByLineId(line.id)!!.product?.id).describedAs("chosen by a person").isNotEqualTo(better[0].id)

        val own = products.save(Product(supplier = supplier, productClass = other, name = "own", source = "upload", attributes = json.writeValueAsString(fuseLine.toMap())))
        assertThat(match(*fuseLine, productClass = other).product?.id).isEqualTo(own.id)
    }

    @Test
    fun `50-60 Hz is compared as what it says`() {
        val both = product("both", "mounting" to "50/60", "poles" to 3)
        product("one", "mounting" to "0.8333333333333334", "poles" to 3)
        val result = match("mounting" to "50/60", "poles" to 3)
        assertThat(result.product?.id).isEqualTo(both.id)
        assertThat(result.verdict("mounting")).isEqualTo("COMPLIANT")
        assertThat(result.others().single()["lineVerdict"].asText()).isEqualTo("DEVIATION")
    }

    private fun define(name: String, type: String = "text", op: String = "eq") = defs.save(AttributeDef(productClass = mccb, name = name, label = name, datatype = type, matchOp = op))

    @Test
    fun `one value spelled in several ways is one value`() {
        listOf("coil_voltage_v", "output_phase", "starter_type", "belt_series", "frequency_hz").forEach { define(it) }
        val p = product("p", "coil_voltage_v" to "24VAC", "output_phase" to "Three", "starter_type" to "Nonreversing", "belt_series" to "H Series", "frequency_hz" to "60/50")
        fun answer(name: String, asked: Any) = match(name to asked, "poles" to 9).others().singleOrNull()?.get("attributeVerdicts")?.single { it["attr"].asText() == name }?.get("verdict")?.asText()
            ?: match(name to asked).let { if (it.product?.id == p.id) it.verdict(name) else "none" }

        listOf("coil_voltage_v" to 24, "coil_voltage_v" to "24 V", "coil_voltage_v" to "24 V AC", "output_phase" to 3, "output_phase" to "3-phase", "output_phase" to "three phase",
            "starter_type" to "non-reversing", "starter_type" to "Non Reversing", "belt_series" to "H", "frequency_hz" to "50/60", "frequency_hz" to "50/60 Hz").forEach { (name, asked) ->
            assertThat(answer(name, asked)).describedAs("$name $asked").isEqualTo("COMPLIANT")
        }
        listOf("output_phase" to 1, "starter_type" to "reversing", "belt_series" to "L", "frequency_hz" to "50").forEach { (name, asked) ->
            assertThat(answer(name, asked)).describedAs("$name $asked").isNotEqualTo("COMPLIANT")
        }
    }

    @Test
    fun `24 V AC is not 24 V DC, whichever way the tender says it`() {
        define("coil_voltage_v")
        val (ac, dc) = listOf("24VAC", "24V DC").map { product(it, "coil_voltage_v" to it, "poles" to 3) }
        fun contract(unit: String, span: String) = """{"attributes":[{"name":"coil_voltage_v","comparator":"eq","unit":"$unit","source_span":"$span"}]}"""

        val asked = match("coil_voltage_v" to 24, "poles" to 3, contract = contract("V", "24 VAC coil"))
        assertThat(asked.product?.id).isEqualTo(ac.id)
        assertThat(json.readTree(asked.attributeVerdicts)[0]["required"].asText()).isEqualTo("24 V AC")
        val other = asked.others().single { it["productId"].asLong() == dc.id }["attributeVerdicts"].single { it["attr"].asText() == "coil_voltage_v" }
        assertThat(other["verdict"].asText() to other["cause"].asText()).isEqualTo("DEVIATION" to "wrong_value")

        assertThat(match("coil_voltage_v" to 24, "poles" to 3, contract = contract("VDC", "24")).product?.id).isEqualTo(dc.id)
        assertThat(match("coil_voltage_v" to "24 V DC", "poles" to 3).product?.id).isEqualTo(dc.id)
        assertThat(match("coil_voltage_v" to 120, "poles" to 3).product).isNull()
    }

    @Test
    fun `a product with several voltages answers with the one asked for, AC and DC apart`() {
        define("voltage_v"); define("supply_voltage_v", "numeric", "gte")
        product("block", "voltage_v" to "600V AC/300V DC", "supply_voltage_v" to "240V AC; 24V DC", "poles" to 3)
        fun verdict(name: String, asked: Any): String {
            val r = match(name to asked, "poles" to 3)
            return if (r.product != null) r.verdict(name) else r.others().single()["attributeVerdicts"].single { it["attr"].asText() == name }["verdict"].asText()
        }
        listOf(600, "600 V AC", "300 V DC").forEach { assertThat(verdict("voltage_v", it)).describedAs("$it").isEqualTo("COMPLIANT") }
        listOf(480, "600 V DC", "300 V AC").forEach { assertThat(verdict("voltage_v", it)).describedAs("$it").isEqualTo("DEVIATION") }
        assertThat(verdict("voltage_v", 300)).describedAs("only as DC, and the tender does not say").isEqualTo("UNVERIFIABLE")
        assertThat(verdict("supply_voltage_v", 120)).isEqualTo("COMPLIANT")
        assertThat(verdict("supply_voltage_v", "120 V DC")).isEqualTo("DEVIATION")
        assertThat(verdict("supply_voltage_v", 480)).isEqualTo("DEVIATION")
    }

    @Test
    fun `one of several options is enough for a word`() {
        val both = product("both", "mounting" to "Bolt-Down; DIN Rail", "poles" to 3)
        product("bolt", "mounting" to "Bolt-Down", "poles" to 3)
        assertThat(match("mounting" to "DIN rail", "poles" to 3).product?.id).isEqualTo(both.id)
        assertThat(match("mounting" to "rail", "poles" to 3).status).isNotEqualTo("matched")
    }

    @Test
    fun `a line read before a property or a value got its present name is still understood`() {
        defs.save(defs.findByProductClassId(mccb.id).single { it.name == "mounting" }.copy(valueAliases = """{"DIN":"DIN Rail"}"""))
        jdbc.update("INSERT INTO attribute_alias (tenant_id, class_id, alias, canonical_name) SELECT tenant_id, id, 'thermal_rating', 'insulation_class' FROM product_class WHERE id = ?", mccb.id)
        val h = product("h", "insulation_class" to "H", "mounting" to "DIN Rail", "poles" to 3)

        val r = match("thermal_rating" to "F", "mounting" to "din", "poles" to 3)

        assertThat(r.product?.id to r.status).isEqualTo(h.id to "matched")
        assertThat(r.verdict("insulation_class")).isEqualTo("COMPLIANT")
    }

    private fun motors(vararg properties: Pair<String, String>): ProductClass = classes.save(ProductClass(name = "AC Motor ${UUID.randomUUID()}")).also { c ->
        (properties.toList() + ("poles" to "eq")).forEach { (n, op) -> defs.save(AttributeDef(productClass = c, name = n, label = n, datatype = "numeric", matchOp = op)) }
    }
    private fun motor(c: ProductClass, name: String, vararg specs: Pair<String, Any>) = product(name, null, { it.copy(productClass = c) }, *specs)

    @Test
    fun `power asked in HP finds motors printed in kW by the size the trade calls it, and the other way round`() {
        val c = motors("power_hp" to "gte", "power_kw" to "gte")
        val eleven = motor(c, "m11", "power_kw" to 11.0, "poles" to 4); val fifteen = motor(c, "m15", "power_kw" to 15.0, "poles" to 4)
        motor(c, "m7", "power_kw" to 7.5, "poles" to 4); val imperial = motor(c, "i100", "power_hp" to 100, "poles" to 4); val both = motor(c, "b", "power_hp" to 1.2, "power_kw" to 0.9, "poles" to 2)

        val hp15 = match("power_hp" to 15, "poles" to 4, productClass = c)
        assertThat(hp15.product?.id to hp15.status).isEqualTo(eleven.id to "matched")
        assertThat(hp15.results().getValue("power_hp")["offered"].asText()).isEqualTo("15 hp (11 kw)")
        assertThat(match("power_hp" to 16, "poles" to 4, productClass = c).product?.id).isEqualTo(fifteen.id)
        assertThat(match("power_kw" to 75, "poles" to 4, productClass = c).product?.id).isEqualTo(imperial.id)
        assertThat(match("power_hp" to 1.2, "poles" to 2, productClass = c).let { it.product?.id to it.results().getValue("power_hp")["offered"].asText() }).isEqualTo(both.id to "1.2")
        val odd = motor(c, "m4.1", "power_kw" to 4.1, "poles" to 2); motor(c, "m4.6", "power_kw" to 4.6, "poles" to 2)
        assertThat(match("power_hp" to 5.5, "poles" to 2, productClass = c).product?.id).isEqualTo(odd.id)
        assertThat(match("power_hp" to 125, "poles" to 4, productClass = c).status).isNotEqualTo("matched")
    }

    @Test
    fun `the speed under load is answered by the speed of the field, and by no other field`() {
        val c = motors("nameplate_rpm" to "gte", "synchronous_speed_rpm" to "eq", "power_kw" to "eq")
        val m = listOf(3000, 1500, 1000, 750).associateWith { motor(c, "m$it", "synchronous_speed_rpm" to it, "power_kw" to 11, "poles" to 6000 / it) }
        motor(c, "two", "synchronous_speed_rpm" to "750/1500", "power_kw" to 11)
        fun of(name: String, rpm: Int) = match(name to rpm, "power_kw" to 11, productClass = c)
        listOf("nameplate_rpm", "synchronous_speed_rpm").forEach { name ->
            mapOf(2900 to 3000, 1450 to 1500, 1500 to 1500, 1380 to 1500, 960 to 1000, 720 to 750).forEach { (asked, field) ->
                assertThat(of(name, asked).let { it.product?.id to it.status }).describedAs("$name $asked").isEqualTo(m.getValue(field).id to "matched")
            }
            listOf(900, 1200, 1800, 3600).forEach { assertThat(of(name, it).status).describedAs("$name $it").isNotEqualTo("matched") }
        }
        val verdict = of("nameplate_rpm", 1450).results().getValue("nameplate_rpm")
        assertThat(verdict["offered"].asText() to verdict["verdict"].asText()).isEqualTo("1500 rpm (synchronous)" to "COMPLIANT")
        // A motor that states its own speed is judged by that.
        val own = motor(c, "own", "nameplate_rpm" to 1440, "synchronous_speed_rpm" to 1000, "power_kw" to 15)
        assertThat(match("nameplate_rpm" to 1450, "power_kw" to 15, productClass = c).product?.id).isEqualTo(own.id)
    }

    @Test
    fun `a thermal class printed with its temperature is the letter`() {
        define("thermal_class", op = "gte")
        val f = product("f", "thermal_class" to "155 (F)", "insulation_class" to "155 (F)", "poles" to 4)
        listOf("thermal_class", "insulation_class").forEach { name ->
            assertThat(match(name to "F", "poles" to 4).let { it.product?.id to it.status }).isEqualTo(f.id to "matched")
            assertThat(match(name to "B", "poles" to 4).status).isEqualTo("matched")
            assertThat(match(name to "H", "poles" to 4).status).isNotEqualTo("matched")
        }
    }

    @Test
    fun `a maker's own list answers for its make, and never says that a product is of another`() {
        supplier = suppliers.save(supplier.copy(name = "Vem${supplier.id}  Motors"))
        val maker = "VEM${supplier.id}"
        val own = product("K21R 132 S4", "K21R 132 S4", specs = arrayOf("poles" to 4, "brand" to "K21R"))
        product("sold as well", "poles" to 4, "brand" to "Siemens")

        val asked = match("brand" to maker, "poles" to 4)
        assertThat(asked.product?.id to asked.status).isEqualTo(own.id to "matched")
        assertThat(asked.results().getValue("brand")["offered"].asText()).isEqualTo("Vem${supplier.id}  Motors")
        assertThat(match("brand" to "$maker Motors GmbH", "poles" to 4).status).isEqualTo("matched")

        val other = match("brand" to "ABB", "poles" to 4)
        assertThat(other.product to other.reason).isEqualTo(null to "brand_not_carried")
        fun verdict(id: Long) = other.others().single { it["productId"].asLong() == id }["attributeVerdicts"].single { it["attr"].asText() == "brand" }["verdict"].asText()
        assertThat(verdict(own.id)).describedAs("nobody has said whose it is").isEqualTo("UNVERIFIABLE")

        rule("equal_forbidden")
        fun line(vararg makes: String) = """{"brand_mentions":[${makes.joinToString { """{"brand":"$it","equal_allowed":true}""" }}]}"""
        assertThat(match("poles" to 4, contract = line(maker, "Lovato")).product?.id).isEqualTo(own.id)
    }

    @Test
    fun `products of one catalog that name the breaking capacity differently all answer, and what a person confirmed survives the merge`() {
        val a = product("a", "poles" to 3, "rated_current_a" to 100, "breaking_capacity_ka" to 36)
        val b = product("b", "poles" to 3, "rated_current_a" to 160, "breaking_capacity_415v_ka" to 50)
        val c = product("c", "poles" to 3, "rated_current_a" to 250, "interrupting_capacity_ka" to 70)
        product("d", "poles" to 3, "rated_current_a" to 400, "breaking_capacity_ka" to 36)
        val old = defs.save(AttributeDef(productClass = mccb, name = "interrupting_capacity_ka", label = "x", datatype = "numeric", matchOp = "gte"))
        attributes.save(ProductAttribute(productId = c.id, attrDefId = old.id, valueNum = BigDecimal(65), valueCanonical = BigDecimal(65), provenance = Provenance.HUMAN))
        fun ask(amps: Int, ka: Int, name: String = "breaking_capacity_ka") = match("poles" to 3, "rated_current_a" to amps, name to ka)
        assertThat(ask(160, 50).status).describedAs("before").isNotEqualTo("matched")

        val schema = AttributeSchemaService(classes, defs, products, llm, specNames, attributes)
        assertThat(schema.mergeSameNames(mccb.id)).isEqualTo(1)
        em.flush(); em.clear()

        assertThat(ask(100, 36).let { it.product?.id to it.status }).isEqualTo(a.id to "matched")
        assertThat(ask(160, 50).let { it.product?.id to it.status }).isEqualTo(b.id to "matched")
        assertThat(ask(250, 65).let { it.product?.id to it.status }).isEqualTo(c.id to "matched")
        assertThat(ask(250, 70).status).describedAs("a person said 65").isNotEqualTo("matched")
        assertThat(attributes.findByProductId(c.id).single().let { it.provenance to it.valueNum!!.toInt() }).isEqualTo(Provenance.HUMAN to 65)

        // A line read before the merge asks for a voltage, which is not forgotten: only b is known to hold at 415 V.
        defs.save(AttributeDef(productClass = mccb, name = "breaking_capacity_voltage_v", label = "x", datatype = "numeric", matchOp = "gte"))
        assertThat(ask(100, 36, "breaking_capacity_415v_ka").let { it.product?.id to it.status }).isEqualTo(b.id to "matched")
    }

    @Test
    fun `of two values for one property the one a person confirmed is kept`() {
        val p = product("p", "breaking_capacity_ka" to 36, "icu_ka" to 36)
        val to = defs.findByProductClassId(mccb.id).single { it.name == "breaking_capacity_ka" }
        val from = defs.save(AttributeDef(productClass = mccb, name = "icu_ka", label = "x", datatype = "numeric", matchOp = "gte"))
        fun row(def: AttributeDef, n: Int, by: Provenance) = attributes.save(ProductAttribute(productId = p.id, attrDefId = def.id, valueNum = BigDecimal(n), valueCanonical = BigDecimal(n), provenance = by))
        row(to, 36, Provenance.LLM_PARSE); row(from, 35, Provenance.HUMAN)
        em.flush()

        AttributeSchemaService(classes, defs, products, llm, specNames, attributes).mergeSameNames(mccb.id)
        em.flush(); em.clear()

        assertThat(attributes.findByProductId(p.id).single().let { Triple(it.attrDefId, it.valueNum!!.toInt(), it.provenance) }).isEqualTo(Triple(to.id, 35, Provenance.HUMAN))
    }
}
