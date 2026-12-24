package com.rfp.service.crawl

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/** Thrown when a crawl is asked for while the crawler is switched off. */
class CrawlerDisabledException(message: String = CrawlerSwitch.REASON) : IllegalStateException(message)

/**
 * The crawler's master switch.
 *
 * Crawling supplier websites to discover products is a non-goal of the build spec (§11), so the crawler is
 * **off by default**. The code is deliberately kept — it is durable, resumable and SSRF-hardened, and the
 * decision to stop using it is a product decision that can be reversed by setting `rfp.crawler.enabled=true`.
 * See `docs/specta-build-plan.md`.
 *
 * Off means nothing fetches a supplier page: not a new run, not a resumed one, not the nightly refresh, and
 * not the legacy Playwright path. Reading and cancelling existing runs stays available, because a run that was
 * queued before the switch was thrown still has to be visible and stoppable.
 */
@Component
class CrawlerSwitch(
    @Value("\${rfp.crawler.enabled:false}") val enabled: Boolean = false
) {
    /** Guards every entry point that would fetch a supplier page. */
    fun requireEnabled() {
        if (!enabled) throw CrawlerDisabledException()
    }

    companion object {
        const val REASON: String =
            "The website crawler is switched off (rfp.crawler.enabled=false). Upload a catalog file instead."
    }
}
