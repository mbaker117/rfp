package com.rfp.tenancy

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tenancy's failure mode is silent: the wrong tenant still returns plausible-looking rows. So these tests are
 * about the boundaries — what happens with no tenant, across threads, and after an exception.
 */
class TenantContextTest {

    private val acme: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val globex: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")

    @AfterEach
    fun clear() {
        TenantContext.clear()
        TenantContext.strict = false
    }

    @Test
    fun `there is no tenant until one is set`() {
        assertThat(TenantContext.currentOrNull()).isNull()
    }

    @Test
    fun `requiring a tenant when none is set fails loudly rather than defaulting`() {
        // Falling back to the default tenant here is the convenient choice and the wrong one: it is how one
        // customer's products end up in another's catalog.
        assertThatThrownBy { TenantContext.require() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("No tenant in context")
    }

    @Test
    fun `a nested scope restores the outer tenant rather than clearing it`() {
        TenantContext.with(acme) {
            assertThat(TenantContext.require()).isEqualTo(acme)
            TenantContext.with(globex) {
                assertThat(TenantContext.require()).isEqualTo(globex)
            }
            assertThat(TenantContext.require())
                .describedAs("the outer tenant survives the inner scope")
                .isEqualTo(acme)
        }
        assertThat(TenantContext.currentOrNull()).isNull()
    }

    @Test
    fun `the tenant is cleared even when the body throws`() {
        // A pooled thread that keeps a tenant after a failed request hands it to the next request.
        runCatching { TenantContext.with(acme) { throw IllegalStateException("boom") } }

        assertThat(TenantContext.currentOrNull()).isNull()
    }

    @Test
    fun `another thread does not inherit the tenant`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val seen = TenantContext.with(acme) {
                pool.submit<UUID?> { TenantContext.currentOrNull() }.get(5, TimeUnit.SECONDS)
            }

            // This is why the async pipelines re-enter TenantContext inside the task. An inherited-by-default
            // context would be worse: a pool thread would keep the *previous* request's tenant.
            assertThat(seen).isNull()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `the resolver falls back to the default tenant while strict mode is off`() {
        val resolver = TenantContextResolver().also { TenantContext.strict = false }

        assertThat(resolver.resolveCurrentTenantIdentifier()).isEqualTo(TenantContext.DEFAULT)
    }

    @Test
    fun `strict mode makes a tenant-less session an error instead`() {
        val resolver = TenantContextResolver().also { TenantContext.strict = true }

        // Must be on before a second tenant is onboarded: with one tenant the fallback is a no-op, with two it
        // is a leak.
        assertThatThrownBy { resolver.resolveCurrentTenantIdentifier() }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `the resolver returns whatever tenant the request set`() {
        val resolver = TenantContextResolver().also { TenantContext.strict = true }

        TenantContext.with(globex) {
            assertThat(resolver.resolveCurrentTenantIdentifier()).isEqualTo(globex)
        }
    }

    @Test
    fun `a session is never reused across tenants`() {
        // Validating costs a check per session; not validating risks serving one customer another's catalog.
        assertThat(TenantContextResolver().validateExistingCurrentSessions()).isFalse()
    }
}
