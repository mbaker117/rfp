package com.rfp.repository

import com.rfp.domain.AuditEvent
import com.rfp.domain.MatchRule
import org.springframework.data.jpa.repository.JpaRepository

interface MatchRuleRepository : JpaRepository<MatchRule, Long> {
    fun findByActiveTrue(): List<MatchRule>
    fun deleteByScopeAndScopeRef(scope: String, scopeRef: String)
}

interface AuditEventRepository : JpaRepository<AuditEvent, Long> {
    fun findByEntityAndEntityIdOrderByIdDesc(entity: String, entityId: Long): List<AuditEvent>
}
