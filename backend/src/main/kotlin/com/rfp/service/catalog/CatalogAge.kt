package com.rfp.service.catalog

import com.rfp.domain.Supplier
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * How old what we know about a supplier's products is (§4.3, §6.5). Two different questions: [due] asks whether
 * somebody should look for a new edition, [oldSince] whether a client should be told that nobody has.
 */
@Component
class CatalogAge(@Value("\${rfp.catalog.stale-after-days:90}") private val staleAfterDays: Long = 90) {
    internal var clock: Clock = Clock.systemUTC()

    fun due(supplier: Supplier): Boolean = supplier.catalogAsOf?.let { Duration.between(it, clock.instant()).toDays() >= supplier.refreshDays } ?: true

    /** The day the catalog was last checked, when that is too long ago to rely on in silence. Null as well when nobody ever recorded one. */
    fun oldSince(asOf: Instant?): LocalDate? = asOf?.takeIf { Duration.between(it, clock.instant()).toDays() > staleAfterDays }?.atZone(ZoneOffset.UTC)?.toLocalDate()

    fun note(asOf: Instant?): String? = oldSince(asOf)?.let { "The supplier's catalog was last checked on $it" }
}
