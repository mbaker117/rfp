package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.rfp.domain.MatchRule
import com.rfp.domain.ProductClass
import com.rfp.domain.Tender
import com.rfp.repository.MatchRuleRepository
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

/** What a rule did to a line, kept with the result (`match_result.rules_applied`). */
data class AppliedRule(val ruleId: Long, val version: Int, val type: String, val note: String?, val effect: String)

data class Accessory(val ruleId: Long, val mpn: String, /** Null when none of the tender's suppliers offers it. */ val productId: Long?, val name: String?)

/**
 * The rules engine of §6.6. Order is fixed: whether a substitute is allowed, exclude, require, accessories, prefer.
 * Within a type a lower priority number comes first.
 *
 * Rules only narrow, order or add. None can make a product compliant, or bring back one the requirements refused.
 */
@Service
open class RuleEngine(private val repo: MatchRuleRepository, private val jdbc: JdbcTemplate) {
    private val log = LoggerFactory.getLogger(javaClass)

    internal class Loaded(val rule: MatchRule, val predicate: RulePredicate)

    /** The active rules that can concern [tender]; those about a class or a make are settled per line and product. */
    open fun forTender(tender: Tender): TenderRules {
        val rules = repo.findByActiveTrue().filter { it.userId == null || it.userId == tender.userId }.filter { r ->
            when (r.scope) {
                "client" -> same(r.scopeRef, tender.clientRef)
                "consultant" -> same(r.scopeRef, tender.consultant)
                "tender" -> r.scopeRef == tender.id.toString()
                else -> true
            }
        }.sortedWith(compareBy({ it.priority }, { it.id })).mapNotNull { r ->
            runCatching { Loaded(r, RulePredicate.parse(r.predicate, r.type, r.scope)) }
                .onFailure { log.error("Rule {} cannot be read and is not applied: {}", r.id, it.message) }.getOrNull()
        }
        return TenderRules(rules, jdbc)
    }

    companion object {
        internal fun same(a: String?, b: String?) = !a.isNullOrBlank() && !b.isNullOrBlank() && phrase(a) == phrase(b)
    }
}

class TenderRules internal constructor(private val rules: List<RuleEngine.Loaded>, private val jdbc: JdbcTemplate) {

    fun forLine(text: String, description: String, attributes: Map<String, Any?>, classes: List<ProductClass>): LineRules {
        if (rules.isEmpty()) return LineRules(emptyList(), jdbc)
        val facts = Facts { field ->
            when (field) {
                "text" -> IndexValue.of(field, text)
                "description" -> IndexValue.of(field, description)
                "class" -> classes.firstOrNull()?.let { IndexValue.of(field, it.name) }
                else -> IndexValue.of(field, attributes[field])
            }
        }
        return LineRules(rules.filter { r ->
            (r.rule.scope != "class" || classes.any { RuleEngine.same(it.name, r.rule.scopeRef) }) &&
                // A line that does not state what the condition asks about does not meet it.
                (r.predicate.whenLine == null || r.predicate.whenLine.test(facts) == true)
        }, jdbc)
    }
}

/** The rules whose conditions a line meets, applied to its products. */
class LineRules internal constructor(private val rules: List<RuleEngine.Loaded>, private val jdbc: JdbcTemplate) {
    private val applied = linkedMapOf<Long, AppliedRule>()
    val log: List<AppliedRule> get() = applied.values.toList()

    private fun of(type: String) = rules.filter { it.rule.type == type }
    private fun note(r: RuleEngine.Loaded, effect: String) { applied[r.rule.id] = AppliedRule(r.rule.id, r.rule.version, r.rule.type, r.rule.note, effect) }

    /**
     * The makes a line must keep to because a rule forbids substitutes, although the tender allows them or does not
     * say. Empty when no rule does. A tender that itself insists on a make is not affected: no rule loosens that.
     */
    fun lockedMakes(contract: JsonNode?): List<String> {
        val brands = contract?.get("brand_mentions")?.mapNotNull { b -> b["brand"]?.asText()?.takeIf { it.isNotBlank() } }.orEmpty()
        val decisive = rules.filter { it.rule.type == "equal_forbidden" || it.rule.type == "equal_allowed" }
            // At the same priority the stricter one wins (§6.9: a consultant forbids what the line allows).
            .minWithOrNull(compareBy({ it.rule.priority }, { if (it.rule.type == "equal_forbidden") 0 else 1 })) ?: return emptyList()
        if (brands.isEmpty() || decisive.rule.type == "equal_allowed") return emptyList()
        note(decisive, "Keeps to ${brands.joinToString(" or ")}")
        return brands
    }

    /** [pool] without what a rule rules out. A product that does not state what a rule requires does not pass it. */
    fun allowed(pool: List<Candidate>): List<Candidate> {
        val narrowing = of("exclude") + of("require")
        if (narrowing.isEmpty() || pool.isEmpty()) return pool
        val facts = facts(pool.map { it.productId }, narrowing)
        return narrowing.fold(pool) { left, r ->
            // Whether a product meets the condition, for the products the rule is about.
            val met = left.filter { r.concerns(facts.getValue(it.productId)) == true }.associateWith { r.predicate.product?.test(facts.getValue(it.productId)) }
            val out = met.filterValues { if (r.rule.type == "exclude") r.predicate.product == null || it == true else it != true }
            if (out.isNotEmpty()) {
                val unknown = if (r.rule.type == "require") out.count { it.value == null } else 0
                note(r, "Ruled out ${out.size} product(s)" + if (unknown > 0) ", $unknown of them because the catalog does not say" else "")
            }
            left.filter { it !in out }
        }
    }

    /** [pool] reduced to products of one of [makes]; one that states no make is not known to be of any. */
    fun ofMake(pool: List<Candidate>, makes: List<String>): List<Candidate> {
        val facts = facts(pool.map { it.productId }, emptyList())
        val make = Condition.Leaf("brand", "in", makes.mapNotNull { IndexValue.of("brand", it) })
        return pool.filter { c ->
            val own = facts.getValue(c.productId)
            // The supplier's name stands in where a product states no make, as in HardFilter.
            make.test(if (own.of("brand") != null) own else Facts { field -> own.of(if (field == "brand") "supplier" else field) }) == true
        }
    }

    /** Products a rule prefers, best first; they lead among products that are equally compliant, and nowhere else. */
    fun preferred(ids: Collection<Long>): List<Long> {
        val prefer = of("prefer")
        if (prefer.isEmpty() || ids.isEmpty()) return emptyList()
        val facts = facts(ids, prefer)
        return prefer.flatMap { r -> ids.filter { id -> facts.getValue(id).let { r.concerns(it) == true && (r.predicate.product == null || r.predicate.product.test(it) == true) } }
            .also { hits -> if (hits.isNotEmpty()) hitsOf[r.rule.id] = hits.toSet() } }.distinct()
    }
    private val hitsOf = mutableMapOf<Long, Set<Long>>()

    /** Records the preference that put [chosen] first, if one did. */
    fun chose(chosen: Long) { of("prefer").firstOrNull { chosen in hitsOf[it.rule.id].orEmpty() }?.let { note(it, "Put first among equally compliant products") } }

    fun accessories(chosen: Long, tenantId: java.util.UUID, supplierIds: Collection<Long>): List<Accessory> {
        val bundles = of("accessory_bundle")
        if (bundles.isEmpty()) return emptyList()
        val facts = facts(listOf(chosen), bundles)[chosen] ?: return emptyList()
        return bundles.filter { r -> r.concerns(facts) == true && (r.predicate.product == null || r.predicate.product.test(facts) == true) }.map { r ->
            val mpn = r.predicate.accessoryMpn!!
            val found = jdbc.query("SELECT p.id, p.name FROM product p WHERE p.tenant_id = ? AND p.supplier_id = ANY (?) AND lower(p.mpn) = lower(?) AND ${HardFilter.OFFERED} ORDER BY p.id LIMIT 1",
                { rs, _ -> rs.getLong(1) to rs.getString(2) }, tenantId, supplierIds.toTypedArray(), mpn).firstOrNull()
            note(r, if (found == null) "Needs $mpn, which no chosen supplier offers" else "Added $mpn")
            Accessory(r.rule.id, mpn, found?.first, found?.second)
        }.distinctBy { it.mpn.lowercase() }
    }

    /** Whether a rule about one make is about this product; null when the catalog does not state its make. */
    private fun RuleEngine.Loaded.concerns(f: Facts): Boolean? =
        if (rule.scope != "principal") true else Condition.Leaf("brand", "eq", listOf(IndexValue.of("brand", rule.scopeRef)!!)).test(f)

    /** Only the properties the rules ask for, because a class can hold thousands of products. */
    private fun facts(ids: Collection<Long>, rules: List<RuleEngine.Loaded>): Map<Long, Facts> {
        val names = rules.flatMap { it.predicate.product?.fields.orEmpty() }.toSet() - OWN
        val values = mutableMapOf<Long, MutableMap<String, IndexValue>>()
        if (names.isNotEmpty()) jdbc.query("SELECT product_id, name, num, num_hi, txt, match_key FROM product_index_value WHERE product_id = ANY (?) AND name = ANY (?)", { rs ->
            values.getOrPut(rs.getLong(1)) { mutableMapOf() }[rs.getString(2)] = IndexValue(rs.getObject(3) as Double?, rs.getObject(4) as Double?, rs.getString(5), rs.getString(6))
        }, ids.toTypedArray(), names.toTypedArray())
        val out = mutableMapOf<Long, Facts>()
        jdbc.query("""SELECT p.id, p.mpn, p.name, i.brand, c.name AS class, s.name AS supplier FROM product p JOIN supplier s ON s.id = p.supplier_id
                LEFT JOIN product_index i ON i.product_id = p.id LEFT JOIN product_class c ON c.id = p.class_id WHERE p.id = ANY (?)""", { rs ->
            val own = mapOf("id" to rs.getLong("id"), "mpn" to rs.getString("mpn"), "name" to rs.getString("name"), "brand" to rs.getString("brand"), "class" to rs.getString("class"), "supplier" to rs.getString("supplier"))
            val stated = values[rs.getLong("id")].orEmpty()
            out[rs.getLong("id")] = Facts { field -> if (field in OWN) IndexValue.of(field, own[field]) else stated[field] }
        }, ids.toTypedArray())
        return out
    }

    private companion object { val OWN = setOf("id", "mpn", "name", "brand", "class", "supplier") }
}
