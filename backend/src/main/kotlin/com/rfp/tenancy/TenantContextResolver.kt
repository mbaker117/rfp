package com.rfp.tenancy

import org.hibernate.context.spi.CurrentTenantIdentifierResolver
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Tells Hibernate which tenant the current work belongs to, so `@TenantId` filters every read and populates
 * every write (spec §3, §8.2 "every retrieval query tenant-scoped").
 *
 * **Instantiated by Hibernate, not by Spring.** `application.yml` names this class in
 * `hibernate.tenant_identifier_resolver` and Hibernate constructs it with its no-arg constructor.
 *
 * That indirection is deliberate and was learned the hard way. Supplying the resolver as a Spring bean — whether
 * a `@Configuration` or an `@AutoConfiguration` — works for the application and fails for every `@DataJpaTest`
 * slice, because a slice loads only its own curated set of configurations. A `SessionFactory` built from
 * `@TenantId` entities with no resolver does not degrade; it refuses to open a session at all
 * ("configured for multi-tenancy, but no tenant identifier specified"), so all 39 database-backed tests died.
 * Reading the tenant from an object with no Spring dependency means the same resolver is in force in the
 * application, in a slice, and in a plain unit test.
 */
class TenantContextResolver : CurrentTenantIdentifierResolver<UUID> {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun resolveCurrentTenantIdentifier(): UUID {
        TenantContext.currentOrNull()?.let { return it }

        if (TenantContext.strict) return TenantContext.require()   // throws, with the explanation

        // Single-tenant deployment: everything already belongs to the default tenant, so this is where login,
        // startup, scheduled work and the test slices land. Logged at debug rather than warn because in a
        // single-tenant deployment it is the normal case and a per-session warning would drown the log; the
        // paths that need scoping are found by turning strict mode on, not by reading warnings.
        log.debug("No tenant in context; using the default tenant")
        return TenantContext.DEFAULT
    }

    /**
     * False: a session opened for one tenant must not be reused for another. The check costs little and the
     * failure it prevents is serving one customer another's catalog.
     */
    override fun validateExistingCurrentSessions(): Boolean = false
}
