package com.rfp.service.matching

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonPropertyOrder
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.Product
import com.rfp.repository.ProductRepository
import com.rfp.service.catalog.CatalogAge
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** One requirement and how one product answers it (`attributeResult` in `/contracts/compliance-verdict.schema.json`). */
data class AttributeResult(
    val attr: String,
    /** As the client would read it, comparator and unit included: `>=25 kA`. */
    val required: String,
    /** Null when the product does not state it, which is never compliant and never a deviation. */
    val offered: String?,
    val verdict: Answer,
    val cause: String? = null,
    /** Where the offered value came from. A deviation read off a web page is weaker evidence than one from a feed. */
    val provenance: String? = null,
    @get:JsonProperty("safety_critical") val safetyCritical: Boolean = false,
    /** Shown, and decides nothing. */
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val informational: Boolean = false,
)

/** The words of a line that name a product: its number, its name, or a synonym somebody taught. */
data class Named(val words: String, val byAlias: Boolean = false)

/** M4's answer for one line and one product (§6.5, §13A). */
@JsonPropertyOrder("line_id", "product_id", "attribute_results", "line_verdict")
data class ComplianceVerdict(
    @get:JsonProperty("line_id") val lineId: Long,
    @get:JsonProperty("product_id") val productId: Long,
    @get:JsonProperty("attribute_results") val results: List<AttributeResult>,
    @get:JsonProperty("staleness_note") val stalenessNote: String? = null,
) {
    private val binding get() = results.filterNot { it.informational }

    @get:JsonProperty("line_verdict") val lineVerdict: Answer get() = aggregate(results)
    /** Share of the requirements confirmed. For reports; nothing is decided from it. */
    val score: Int get() = if (binding.isEmpty()) 0 else binding.count { it.verdict == Answer.COMPLIANT } * 100 / binding.size
    @get:JsonProperty("engine_version") val engineVersion: String get() = ENGINE

    companion object {
        /** Raise it when the same line and product could get another verdict. */
        const val ENGINE = "m4-1.14"

        /**
         * Fail-safe (§6.5). One known shortfall makes the line a deviation, a safety matter or not: the spec names only
         * the safety case, and calling the others "cannot tell" would hide something we do know. After that, one
         * requirement nobody can confirm makes the line unverifiable, and so does having nothing to confirm.
         */
        fun aggregate(results: List<AttributeResult>): Answer {
            val binding = results.filterNot { it.informational }.map { it.verdict }
            return when {
                Answer.DEVIATION in binding -> Answer.DEVIATION
                Answer.UNVERIFIABLE in binding || binding.isEmpty() -> Answer.UNVERIFIABLE
                else -> Answer.COMPLIANT
            }
        }
    }
}

/**
 * Turns the answers of [HardFilter] into verdicts that say what was asked, what is offered and why. The matcher, a
 * search for another product and a person's own choice all go through here, so one product cannot be compliant on one
 * screen and not on another.
 */
@Service
open class ComplianceChecker(
    private val filter: HardFilter,
    private val index: MatchIndex,
    private val productRepo: ProductRepository,
    private val jdbc: JdbcTemplate,
    private val age: CatalogAge = CatalogAge(),
) {
    private val mapper = ObjectMapper()

    /** Verdicts for [productIds], which the match index must already hold; an unknown product is left out. */
    /** [named]: what in the line names the product, which is then a requirement it meets or not. */
    open fun check(tenantId: UUID, lineId: Long, requirements: List<Requirement>, productIds: Collection<Long>, named: Named? = null): Map<Long, ComplianceVerdict> {
        val products = productRepo.findAllById(productIds)
        if (products.isEmpty()) return emptyMap()
        // A part number belongs to the product itself, not to its properties.
        val (numbers, compared) = requirements.partition { it.name == MPN }
        val answers = filter.answers(tenantId, products.map { it.id }, compared).associateBy { it.productId }
        val offered = index.values(products.map { it.id })
        val sources = provenance(products.map { it.id })
        val checked = lastChecked(products.map { it.id })
        val suppliers = if (compared.any { it.op == Requirement.BRAND }) supplierNames(products.map { it.id }) else emptyMap()
        return products.associate { p ->
            val stored = mapper.readTree(p.attributes)
            val identity = numbers.map { identity(MPN, it.stated.toString(), p.mpn) } +
                listOfNotNull(named?.takeIf { numbers.isEmpty() }?.let {
                    when {
                        // A person said that these words mean this product.
                        it.byAlias -> AttributeResult("name", it.words, p.name, Answer.COMPLIANT, provenance = "human")
                        it.words.equals(p.mpn?.trim(), ignoreCase = true) -> identity(MPN, it.words, p.mpn)
                        else -> identity("name", it.words, p.name)
                    }
                })
            val results = compared.mapIndexed { i, r ->
                val txt = if (r.op == Requirement.BRAND) offered[p.id]?.get(Requirement.BRAND) else offered[p.id]?.get(r.name)
                    ?: r.fieldSpeed?.let { offered[p.id]?.get(it) }?.let { "$it rpm (synchronous)" }
                // The catalog's own spelling, unless what was compared is a correction of it.
                val own = stored[r.name]?.takeIf { it.isValueNode && !it.isNull }?.asText()?.takeIf { IndexValue.of(r.name, it)?.txt == txt }
                val answer = answers[p.id]?.answers?.get(i) ?: Answer.UNVERIFIABLE
                // Confirmed without a make of its own: the supplier is the maker, see HardFilter.
                val value = (if (r.op == Requirement.BRAND && txt == null) suppliers[p.id]?.takeIf { answer == Answer.COMPLIANT } else own) ?: txt
                AttributeResult(r.name, r.text, value?.let { r.withUnit(it) }, answer, cause(r, answer, value),
                    value?.let { sources[p.id]?.let { it[r.name] ?: it[StandIn.of(r.name)] } ?: if (p.source == "scrape") "scrape" else "llm_parse" }, r.safety, r.informational)
            }
            p.id to ComplianceVerdict(lineId, p.id, identity + results, staleness(p, checked[p.id]))
        }
    }

    private fun identity(attr: String, required: String, offered: String?): AttributeResult = when {
        offered.isNullOrBlank() -> AttributeResult(attr, required, null, Answer.UNVERIFIABLE, "product_missing_attr")
        offered.trim().equals(required.trim(), ignoreCase = true) -> AttributeResult(attr, required, offered, Answer.COMPLIANT)
        else -> AttributeResult(attr, required, offered, Answer.DEVIATION, "wrong_value")
    }

    private fun cause(r: Requirement, answer: Answer, offered: String?): String? = when (answer) {
        Answer.COMPLIANT -> null
        Answer.UNVERIFIABLE -> when {
            !r.known -> "no_attribute_def"
            offered != null -> "value_not_comparable"
            else -> "product_missing_attr"
        }
        Answer.DEVIATION -> if (r.otherCurrent != null && IndexValue.current(offered.orEmpty()).let { it != null && it != r.current }) "wrong_value" else when (r.op) {
            "gte", "gt" -> "below_requirement"
            "lte", "lt" -> "above_limit"
            else -> "wrong_value"
        }
    }

    private fun staleness(p: Product, checked: Instant?): String? = when {
        p.lifecycle != "active" -> "This product is ${p.lifecycle}"
        p.isStale -> "This product was missing from the supplier's latest catalog"
        else -> age.note(checked)
    }

    /** By query, not through `product.supplier`, which is not loaded everywhere this runs. */
    private fun lastChecked(ids: List<Long>): Map<Long, Instant?> =
        jdbc.query("SELECT p.id, s.catalog_as_of FROM product p JOIN supplier s ON s.id = p.supplier_id WHERE p.id = ANY (?)", { rs, _ -> rs.getLong(1) to rs.getTimestamp(2)?.toInstant() }, ids.toTypedArray()).toMap()

    private fun supplierNames(ids: List<Long>): Map<Long, String> =
        jdbc.query("SELECT p.id, s.name FROM product p JOIN supplier s ON s.id = p.supplier_id WHERE p.id = ANY (?)", { rs, _ -> rs.getLong(1) to rs.getString(2) }, ids.toTypedArray()).toMap()

    private fun provenance(ids: List<Long>): Map<Long, Map<String, String>> {
        val out = mutableMapOf<Long, MutableMap<String, String>>()
        jdbc.query("SELECT a.product_id, d.name, a.provenance FROM product_attribute a JOIN attribute_def d ON d.id = a.attr_def_id WHERE a.product_id = ANY (?)",
            { rs -> out.getOrPut(rs.getLong(1)) { mutableMapOf() }[rs.getString(2)] = rs.getString(3).lowercase() }, ids.toTypedArray())
        return out
    }

    private companion object { const val MPN = "mpn" }
}
