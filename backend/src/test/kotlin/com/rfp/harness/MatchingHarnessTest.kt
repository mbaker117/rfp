package com.rfp.harness

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.LlmResponse
import com.rfp.service.LlmService
import com.rfp.service.MatchingEngineService
import com.rfp.service.catalog.ClassMatcher
import com.rfp.service.embedding.EmbeddingClient
import com.rfp.service.matching.*
import io.mockk.every
import io.mockk.mockk
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import kotlin.random.Random

/**
 * The matching half of the §9 harness: 100 labelled lines against a frozen catalog of 240 products, both generated
 * from a fixed seed. Compliance is judged by [complies], a few lines of Kotlin that share nothing with the matcher's
 * SQL, so an error in the filter shows as a disagreement and not as agreement with itself.
 *
 * Synthetic. It proves the rules hold and catches regressions; it says nothing about real tenders. The model is
 * replaced by one that misbehaves, because the question here is what a bad answer can do.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class MatchingHarnessTest(
    @Autowired val users: AppUserRepository, @Autowired val tenders: TenderRepository, @Autowired val lines: TenderLineRepository,
    @Autowired val tenderSuppliers: TenderSupplierRepository, @Autowired val suppliers: SupplierRepository, @Autowired val products: ProductRepository,
    @Autowired val classes: ProductClassRepository, @Autowired val defs: AttributeDefRepository, @Autowired val results: MatchResultRepository,
    @Autowired val prices: ProductPriceRepository, @Autowired val centroids: ClassEmbeddingRepository, @Autowired val aliases: ClassAliasRepository, @Autowired val rules: MatchRuleRepository, @Autowired val phrases: MatchAliasRepository,
    @Autowired val em: EntityManager, @Autowired val jdbc: JdbcTemplate,
) {
    private enum class Kind { SPEC, PART_NUMBER, FOREIGN_MAKE, IMPOSSIBLE, NO_CLASS }
    private data class Case(val kind: Kind, val line: TenderLine, val required: Map<String, Any>, val target: Product?)

    private val json = ObjectMapper()
    private val random = Random(20261225)
    private val features = listOf("shunt trip", "motorised", "withdrawable", "plug-in", "weatherproof", "low noise", "stainless", "compact", "heavy duty", "tropicalised")
    private fun specs(p: Product): Map<String, Any> = @Suppress("UNCHECKED_CAST") (json.readValue(p.attributes, Map::class.java) as Map<String, Any>)

    /** The oracle: rated values at least, size at most, everything else equal, silence never enough. */
    private fun complies(p: Product, required: Map<String, Any>): Boolean = required.all { (name, want) ->
        val have = specs(p)[name] ?: return@all false
        when {
            name in setOf("rating", "breaking_capacity") -> (have as Number).toDouble() >= (want as Number).toDouble()
            name == "depth" -> (have as Number).toDouble() <= (want as Number).toDouble()
            have is Number && want is Number -> have.toDouble() == want.toDouble()
            else -> have.toString().equals(want.toString(), ignoreCase = true)
        }
    }

    /** The label of one requirement for one product, again without the matcher's code. */
    private fun label(p: Product, name: String, want: Any): String =
        if (specs(p)[name] == null) "UNVERIFIABLE" else if (name == "brand" && specs(p)[name] != want || name != "brand" && !complies(p, mapOf(name to want))) "DEVIATION" else "COMPLIANT"

    @Test
    fun `100 labelled lines`() {
        val tag = UUID.randomUUID().toString().take(8)
        val supplier = suppliers.save(Supplier(name = "H-$tag"))
        val user = users.save(AppUser(username = "h-$tag", passwordHash = "x"))
        val tender = tenders.save(Tender(userId = user.id, filename = "h", fileType = "pdf"))
        val kinds = listOf("circuit breaker", "contactor", "gate valve", "centrifugal pump").map { name ->
            classes.save(ProductClass(name = "$name $tag")).also { c ->
                listOf("rating" to "gte", "breaking_capacity" to "gte", "depth" to "lte", "poles" to "eq").forEach { (n, op) -> defs.save(AttributeDef(productClass = c, name = n, label = n, datatype = "numeric", matchOp = op)) }
                defs.save(AttributeDef(productClass = c, name = "finish", label = "finish", datatype = "text", matchOp = "eq"))
            }
        }
        val catalog = (0 until 240).map { i ->
            val kind = kinds[i % 4]
            val feature = features[random.nextInt(features.size)]
            val brand = listOf("Orion", "Vega", "Lyra")[random.nextInt(3)]
            val all = mapOf("brand" to brand, "rating" to listOf(16, 25, 40, 63, 100, 160)[random.nextInt(6)], "breaking_capacity" to listOf(16, 25, 36, 50)[random.nextInt(4)],
                "depth" to listOf(70, 90, 110, 150)[random.nextInt(4)], "poles" to listOf(1, 3, 4)[random.nextInt(3)], "finish" to listOf("grey", "white")[random.nextInt(2)])
            // One in five leaves something out, as catalogs do.
            val stated = if (random.nextInt(5) == 0) all - listOf("breaking_capacity", "depth", "finish")[random.nextInt(3)] else all
            products.save(Product(supplier = supplier, productClass = kind, name = "$brand ${kind.name.substringBeforeLast(' ')} $feature", source = "upload",
                mpn = "${brand.take(2).uppercase()}${random.nextInt(10, 99)}${('A'..'Z').random(random)}${('A'..'Z').random(random)}${1000 + i * 7}", attributes = json.writeValueAsString(stated)))
        }
        val loosened = mapOf("rating" to { v: Any -> (v as Int) - random.nextInt(0, 10) }, "breaking_capacity" to { v: Any -> (v as Int) - random.nextInt(0, 6) }, "depth" to { v: Any -> (v as Int) + random.nextInt(0, 15) })

        val cases = (0 until 100).map { n ->
            val kind = when { n < 60 -> Kind.SPEC; n < 75 -> Kind.PART_NUMBER; n < 85 -> Kind.FOREIGN_MAKE; n < 95 -> Kind.IMPOSSIBLE; else -> Kind.NO_CLASS }
            val target = catalog[random.nextInt(catalog.size)]
            val have = specs(target)
            val names = (have.keys - "brand").shuffled(random).take(3)
            var required: Map<String, Any> = names.associateWith { name -> loosened[name]?.invoke(have.getValue(name)) ?: have.getValue(name) }
            if (kind == Kind.IMPOSSIBLE) required = required + ("breaking_capacity" to 200)
            if (kind == Kind.FOREIGN_MAKE) required = required + ("brand" to "Pavo")
            val feature = target.name.substringAfter(target.productClass!!.name.substringBeforeLast(' ')).trim()
            val text = "${feature.split(' ').shuffled(random).joinToString(" ")} ${target.productClass!!.name.substringBeforeLast(' ')}" + if (kind == Kind.PART_NUMBER) " type ${target.mpn!!.dropLast(1)}" else ""
            Case(kind, lines.save(TenderLine(tender = tender, lineNo = "${n + 1}", rawText = text, description = if (kind == Kind.NO_CLASS) "item as shown on drawing" else text, position = n,
                productClass = target.productClass.takeIf { kind != Kind.NO_CLASS }, attributes = json.writeValueAsString(required))), required, target.takeIf { kind == Kind.SPEC || kind == Kind.PART_NUMBER })
        }
        em.flush()

        // Every other answer names products that were never offered; the rest reverse the order they were given.
        var calls = 0
        val llm = mockk<LlmService> {
            every { withTender(any(), any(), any<() -> Unit>()) } answers { thirdArg<() -> Unit>()() }
            every { selectClass(any(), any(), any()) } returns null
            every { rerankProducts(any(), any()) } answers {
                calls++
                LlmResponse("""{"lines":[${Regex("LINE (\\d+):").findAll(secondArg<String>()).joinToString { """{"line":${it.groupValues[1]},"ranking":[{"id":${catalog.random(random).id},"reason":"x"},{"id":424242424242,"reason":"x"}]}""" }}]}""", false)
            }
        }
        val embeddings = EmbeddingClient()
        val retriever = ProductRetriever(jdbc, embeddings)
        MatchingEngineService(tenders, lines, tenderSuppliers, products, defs, results, prices, MatchIndex(jdbc), HardFilter(jdbc), retriever, Reranker(llm),
            ClassScoper(classes, ClassMatcher(embeddings, centroids, aliases, classes, products, llm), retriever, llm), ComplianceChecker(HardFilter(jdbc), MatchIndex(jdbc), products, jdbc), classes, RuleEngine(rules, jdbc), MatchAliasService(phrases, mockk()), ConfidenceProperties(), llm).matchTender(tender, listOf(supplier.id))
        em.flush()

        val answers = cases.associateWith { results.findByLineId(it.line.id)!! }
        fun shown(r: MatchResult) = listOfNotNull(r.product?.id) + json.readTree(r.alternatives).filter { it["relaxations"].isEmpty }.map { it["productId"].asLong() }
        val withTarget = answers.filterKeys { it.target != null }
        val top1 = withTarget.count { (c, r) -> r.product?.id == c.target!!.id }
        val top3 = withTarget.count { (c, r) -> c.target!!.id in shown(r).take(3) }
        val matched = answers.filterValues { it.status == "matched" }
        val wrong = matched.filterNot { (c, r) -> r.product!!.productClass?.id == c.line.productClass?.id && complies(r.product!!, c.required) }
        val possible = answers.filterKeys { c -> c.kind != Kind.NO_CLASS && catalog.any { it.productClass?.id == c.line.productClass?.id && complies(it, c.required) } }
        val notFound = answers.filterValues { it.product == null }
        println("Matching harness: 100 synthetic lines, $calls model calls (all misbehaving)")
        println("  target first: $top1/${withTarget.size}, in the first three: $top3/${withTarget.size}")
        println("  called matched: ${matched.size}, wrongly: ${wrong.size}; something complies: ${possible.size}, found: ${possible.count { it.value.status == "matched" }}")

        // §9 compliance: every verdict shown, for the product chosen and for each alternative, against its label.
        val byId = catalog.associateBy { it.id }
        val judged = answers.flatMap { (c, r) ->
            (listOfNotNull(r.product?.let { it.id to json.readTree(r.attributeVerdicts) }) + json.readTree(r.alternatives).map { it["productId"].asLong() to it["attributeVerdicts"] })
                .flatMap { (id, verdicts) -> verdicts.filter { it["attr"].asText() in c.required }.map {
                    val said = it["verdict"].asText(); val want = c.required.getValue(it["attr"].asText()); val offered = specs(byId.getValue(id))[it["attr"].asText()]
                    // Without a kind of product nobody has said whether more is better, so another number proves nothing.
                    val labelled = if (c.kind == Kind.NO_CLASS && want is Number && offered != null && offered != want) "UNVERIFIABLE" else label(byId.getValue(id), it["attr"].asText(), want)
                    if (said != labelled) println("  MISJUDGED ${c.kind} line ${c.line.lineNo}: $it, labelled $labelled")
                    said to labelled
                } }
        }
        println("  verdicts: ${judged.size}, as labelled: ${judged.count { it.first == it.second }} (${judged.groupingBy { it.second }.eachCount()})")
        assertThat(judged).hasSizeGreaterThan(500)
        assertThat(judged.count { it.first != it.second }).describedAs("misjudged, printed above").isZero()
        assertThat(judged.map { it.second }.toSet()).describedAs("all three verdicts occur").hasSize(3)
        assertThat(matched.values.map { it.lineVerdict }.toSet()).containsExactly("COMPLIANT")

        // §6.7. "Right" is strict here: the very product the line was written from, although others comply just as well.
        println("  routes: ${answers.values.groupingBy { it.route }.eachCount()}")
        val calibration = Calibration.report(withTarget.map { (c, r) -> Judged(r.confidence!!.toDouble(), r.product?.id == c.target!!.id) })
        calibration.buckets.filter { it.judged > 0 }.forEach { println("  confidence ${it.from}-${it.to}: ${it.correct}/${it.judged} the very product") }
        println("  bar for ${Calibration.TARGET}: ${calibration.threshold} (${calibration.above} above, ${calibration.wrongAbove} not the very product, enough: ${calibration.enough})")
        val auto = answers.filterValues { it.route == "auto_suggested" }
        println("  auto-suggested: ${auto.size}, not the very product: ${auto.count { (c, r) -> r.product?.id != c.target?.id }}")
        assertThat(auto.keys.intersect(wrong.keys)).describedAs("suggested as sure and does not comply").isEmpty()
        // §9's headline number, which must never rise, and how many lines it lets through without a question.
        assertThat(auto.count { (c, r) -> r.product?.id != c.target?.id }).describedAs("sure, and not the product meant").isLessThanOrEqualTo((auto.size * Calibration.TARGET).toInt())
        assertThat(auto.size).isGreaterThanOrEqualTo(AUTO_FLOOR)

        assertThat(answers.values.flatMap { r -> listOfNotNull(r.product?.id) + json.readTree(r.alternatives).map { it["productId"].asLong() } }).describedAs("only products of the catalog").isSubsetOf(catalog.map { it.id })
        assertThat(calls).isPositive()
        assertThat(wrong).describedAs("called matched but does not comply").isEmpty()
        assertThat(possible.filterValues { it.status != "matched" }).describedAs("something complies and was not found").isEmpty()
        assertThat(notFound.keys.intersect(possible.keys)).describedAs("not found although something complies").isEmpty()
        assertThat(answers.filterKeys { it.kind == Kind.FOREIGN_MAKE }.values.map { it.reason }).containsOnly("brand_not_carried")
        assertThat(answers.filterKeys { it.kind == Kind.IMPOSSIBLE }.values.map { it.reason }).containsOnly("no_compliant_product")
        assertThat(answers.filterKeys { it.kind == Kind.NO_CLASS }.values.map { it.status }).doesNotContain("matched")
        // Regression floor, from the run this was committed with. Raise it when retrieval improves.
        assertThat(top3).isGreaterThanOrEqualTo(TOP3_FLOOR)
    }

    private companion object { const val TOP3_FLOOR = 73; const val AUTO_FLOOR = 42 }
}
