package com.rfp.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.MatchRule
import com.rfp.repository.AuditEventRepository
import com.rfp.service.matching.MatchRuleService
import com.rfp.service.matching.RuleDraft
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.time.Instant

data class RuleBody(val scope: String, val scopeRef: String? = null, val type: String, val predicate: JsonNode? = null, val note: String? = null, val priority: Int = 100)
data class ActiveBody(val active: Boolean)

data class RuleDto(
    val id: Long, val scope: String, val scopeRef: String?, val type: String, val predicate: JsonNode, val note: String?, val priority: Int,
    val active: Boolean, val version: Int, val source: String,
    /** Set: it applies to this user's tenders only. */
    val userId: Long?, val updatedAt: Instant,
)
data class AuditDto(val actor: Long?, val action: String, val at: Instant, val detail: JsonNode?)

/** Rules for the matcher (§6.6). Admins only, like everything under /admin. */
@RestController
@RequestMapping("/admin/match-rules")
class MatchRuleController(private val rules: MatchRuleService, private val auditRepo: AuditEventRepository) {
    private val mapper = ObjectMapper()

    @GetMapping
    fun list(): List<RuleDto> = rules.list().map(::dto)

    @PostMapping
    fun create(@RequestBody body: RuleBody, auth: Authentication): RuleDto = dto(rules.create(draft(body), auth.userId()))

    @PutMapping("/{id}")
    fun update(@PathVariable id: Long, @RequestBody body: RuleBody, auth: Authentication): RuleDto = dto(rules.update(id, draft(body), auth.userId()))

    @PatchMapping("/{id}")
    fun setActive(@PathVariable id: Long, @RequestBody body: ActiveBody, auth: Authentication): RuleDto = dto(rules.setActive(id, body.active, auth.userId()))

    @PostMapping("/{id}/share")
    fun share(@PathVariable id: Long, auth: Authentication): RuleDto = dto(rules.share(id, auth.userId()))

    @GetMapping("/{id}/history")
    fun history(@PathVariable id: Long): List<AuditDto> =
        auditRepo.findByEntityAndEntityIdOrderByIdDesc(MatchRuleService.ENTITY, id).map { AuditDto(it.actor, it.action, it.at, it.detail?.let(mapper::readTree)) }

    private fun draft(b: RuleBody) = RuleDraft(b.scope, b.scopeRef, b.type, b.predicate?.toString() ?: "{}", b.note, b.priority)
    private fun dto(r: MatchRule) = RuleDto(r.id, r.scope, r.scopeRef, r.type, mapper.readTree(r.predicate), r.note, r.priority, r.active, r.version, r.source, r.userId, r.updatedAt)
}
