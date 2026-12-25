package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.AuditEvent
import com.rfp.repository.AuditEventRepository
import org.springframework.stereotype.Service

/** Records who did what, in the same transaction as the change itself, so that neither exists without the other. */
@Service
open class AuditLog(private val repo: AuditEventRepository) {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    open fun record(actor: Long?, action: String, entity: String, entityId: Long?, detail: Map<String, Any?> = emptyMap()) {
        repo.save(AuditEvent(actor = actor, action = action, entity = entity, entityId = entityId, detail = mapper.writeValueAsString(detail)))
    }
}
