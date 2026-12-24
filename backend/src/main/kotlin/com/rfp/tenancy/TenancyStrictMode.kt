package com.rfp.tenancy

import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * Applies `rfp.tenancy.strict` to [TenantContext] at startup.
 *
 * The flag lives on [TenantContext] rather than being injected into [TenantContextResolver] because Hibernate
 * constructs that resolver itself and knows nothing about Spring configuration. A test slice without this
 * component therefore gets the default (lenient), which is what a slice wants.
 *
 * Strict mode makes a tenant-less Hibernate session an error instead of falling back to the default tenant. It
 * is **off** while this deployment has one tenant — the fallback is then a no-op — and **must be switched on
 * before a second tenant is onboarded**, where the same fallback becomes a cross-tenant leak.
 */
@Component
class TenancyStrictMode(@Value("\${rfp.tenancy.strict:false}") private val strict: Boolean = false) {

    private val log = LoggerFactory.getLogger(javaClass)

    @PostConstruct
    fun apply() {
        TenantContext.strict = strict
        if (strict) {
            log.info("Tenancy is strict: a tenant-less session is an error.")
        } else {
            log.warn(
                "Tenancy is lenient: a session with no tenant falls back to the default tenant. " +
                    "Set rfp.tenancy.strict=true before onboarding a second tenant."
            )
        }
    }
}
