package com.rfp.service.matching

import com.rfp.domain.MatchRule
import com.rfp.repository.MatchRuleRepository
import com.rfp.repository.ProductClassRepository
import com.rfp.service.AuditLog
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

data class RuleDraft(val scope: String, val scopeRef: String? = null, val type: String, val predicate: String = "{}", val note: String? = null, val priority: Int = 100)

/** Keeps rules valid, versioned and accounted for: every change is a new version and an entry in the audit trail. */
@Service
open class MatchRuleService(private val repo: MatchRuleRepository, private val classRepo: ProductClassRepository, private val audit: AuditLog) {

    open fun list(): List<MatchRule> = repo.findAll().sortedWith(compareBy({ TYPES.indexOf(it.type) }, { it.priority }, { it.id }))

    /** [onlyFor]: the user whose own tenders the rule is limited to; null for everybody's. */
    @Transactional
    open fun create(draft: RuleDraft, actor: Long, source: String = "manual", onlyFor: Long? = null): MatchRule {
        val d = checked(draft)
        val rule = repo.save(MatchRule(scope = d.scope, scopeRef = d.scopeRef, type = d.type, predicate = d.predicate, note = d.note, priority = d.priority,
            source = source, userId = onlyFor, createdBy = actor))
        audit.record(actor, "rule_created", ENTITY, rule.id, state(rule))
        return rule
    }

    @Transactional
    open fun update(id: Long, draft: RuleDraft, actor: Long): MatchRule {
        val d = checked(draft)
        return change(id, actor, "rule_changed") { it.copy(scope = d.scope, scopeRef = d.scopeRef, type = d.type, predicate = d.predicate, note = d.note, priority = d.priority) }
    }

    /** The kill switch. Nothing is deleted, so results that name the rule can still be explained. */
    @Transactional
    open fun setActive(id: Long, active: Boolean, actor: Long): MatchRule = change(id, actor, if (active) "rule_switched_on" else "rule_switched_off") { it.copy(active = active) }

    /** Lets a rule one user taught apply to everybody's tenders. */
    @Transactional
    open fun share(id: Long, actor: Long): MatchRule = change(id, actor, "rule_shared") { it.copy(userId = null) }

    private fun change(id: Long, actor: Long, action: String, how: (MatchRule) -> MatchRule): MatchRule {
        val before = repo.findById(id).orElseThrow { NoSuchElementException("Rule $id not found") }
        val after = how(before)
        if (after == before) return before
        val saved = repo.save(after.copy(version = before.version + 1, updatedAt = Instant.now()))
        audit.record(actor, action, ENTITY, id, mapOf("before" to state(before), "after" to state(saved)))
        return saved
    }

    private fun checked(d: RuleDraft): RuleDraft {
        require(d.scope in SCOPES) { "'${d.scope}' is not a scope; use one of ${SCOPES.joinToString()}" }
        require(d.type in TYPES) { "'${d.type}' is not a kind of rule; use one of ${TYPES.joinToString()}" }
        val ref = d.scopeRef?.trim()?.ifEmpty { null }
        require((d.scope == "global") == (ref == null)) { if (ref == null) "Say which ${d.scope} this rule is for" else "A global rule is not for one ${ref}" }
        require(d.predicate.length <= 20_000 && (ref?.length ?: 0) <= 200 && (d.note?.length ?: 0) <= 1_000) { "This rule is too long" }
        require(ref == null || phrase(ref).isNotEmpty()) { "'$ref' is not a name" }
        if (d.scope == "class") require(classRepo.findAll().any { RuleEngine.same(it.name, ref) }) { "There is no product class named '$ref'" }
        RulePredicate.parse(d.predicate, d.type, d.scope)
        return d.copy(scopeRef = ref, note = d.note?.trim()?.ifEmpty { null })
    }

    private fun state(r: MatchRule) = mapOf("scope" to r.scope, "scopeRef" to r.scopeRef, "type" to r.type, "predicate" to r.predicate, "note" to r.note,
        "priority" to r.priority, "active" to r.active, "version" to r.version, "userId" to r.userId)

    companion object {
        const val ENTITY = "match_rule"
        /** In the order they are applied. */
        val TYPES = listOf("equal_forbidden", "equal_allowed", "exclude", "require", "accessory_bundle", "prefer")
        val SCOPES = listOf("global", "client", "consultant", "class", "principal", "tender")
    }
}
