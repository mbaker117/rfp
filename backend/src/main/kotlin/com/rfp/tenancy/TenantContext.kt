package com.rfp.tenancy

import java.util.UUID

/**
 * Which tenant the work on this thread belongs to (spec §3; §11 excludes cross-tenant learning).
 *
 * Held in a thread-local because it is ambient to everything a request does: the alternative is threading a
 * tenant id through every service signature, and the one place it gets forgotten is the one that leaks.
 *
 * Async work does **not** inherit it — `@Async` runs on a pool thread with its own locals — so the catalog and
 * tender pipelines re-enter [with] inside the task, exactly as they already do for `LlmService.withIngest`.
 * That is deliberate: an inherited-by-default context silently keeps the *previous* request's tenant on a pooled
 * thread, which is the worst possible failure here.
 */
object TenantContext {

    /** The tenant every pre-tenancy row was backfilled to (V16). */
    val DEFAULT: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")

    /**
     * When true, a tenant-less session is an error rather than a fallback to [DEFAULT]. Set from
     * `rfp.tenancy.strict` by [TenancyStrictMode]; held here because [TenantContextResolver] is built by
     * Hibernate and cannot be injected.
     */
    @Volatile
    var strict: Boolean = false

    private val current = ThreadLocal<UUID?>()

    /** The current tenant, or null outside any request — login, a scheduled job before it picks a tenant. */
    fun currentOrNull(): UUID? = current.get()

    /**
     * The current tenant, failing loudly when there is none.
     *
     * Falling back to [DEFAULT] here would be the convenient choice and the wrong one: a write that reaches this
     * with no tenant set is a code path nobody scoped, and quietly filing it under the default tenant is how one
     * customer's products end up in another's catalog.
     */
    fun require(): UUID = current.get()
        ?: throw IllegalStateException(
            "No tenant in context. Every tenant-scoped operation must run inside TenantContext.with(...); " +
                "async tasks must re-enter it, because a pool thread does not inherit the caller's tenant."
        )

    /** Runs [body] as [tenantId], restoring whatever was set before. */
    fun <T> with(tenantId: UUID, body: () -> T): T {
        val previous = current.get()
        current.set(tenantId)
        try {
            return body()
        } finally {
            // Restore rather than clear: a nested call must not strip the outer tenant, and a pooled thread must
            // not keep this one.
            current.set(previous)
        }
    }

    /** Clears the tenant, for the end of a request and for tests. */
    fun clear() = current.remove()
}
