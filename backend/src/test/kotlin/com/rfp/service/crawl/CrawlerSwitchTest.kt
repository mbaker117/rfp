package com.rfp.service.crawl

import com.rfp.controller.CrawlController
import com.rfp.domain.CrawlRun
import com.rfp.domain.CrawlRunStatus
import com.rfp.domain.Supplier
import com.rfp.job.CatalogRefreshJob
import com.rfp.job.CrawlBatchJob
import com.rfp.repository.CrawlRunRepository
import com.rfp.repository.SupplierRepository
import com.rfp.service.LlmService
import com.rfp.service.ScrapeService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.concurrent.Executor

/**
 * The crawler is switched off but kept (§11; product decision 2026-12-24). Off has to mean that nothing
 * fetches a supplier page by any route — a new run, a resumed run, the nightly refresh, or the legacy
 * Playwright path — while an existing run stays readable and cancellable.
 */
class CrawlerSwitchTest {

    private val off = CrawlerSwitch(enabled = false)

    private fun coordinator(
        switch: CrawlerSwitch,
        runRepo: CrawlRunRepository = mockk(relaxed = true),
    ) = CrawlCoordinator(
        runRepo = runRepo,
        urlRepo = mockk(relaxed = true),
        observationRepo = mockk(relaxed = true),
        supplierRepo = mockk(relaxed = true),
        fetcher = mockk(relaxed = true),
        pageParser = mockk(relaxed = true),
        classifier = mockk(relaxed = true),
        extractor = mockk(relaxed = true),
        canonicalizer = UrlCanonicalizer(),
        sitemapParser = mockk(relaxed = true),
        crawlMetrics = mockk(relaxed = true),
        completenessService = mockk(relaxed = true),
        crawlReconciler = mockk(relaxed = true),
        objectMapper = com.fasterxml.jackson.databind.ObjectMapper(),
        crawlerSwitch = switch,
    )

    @Test
    fun `no new run can be queued while the crawler is off`() {
        assertThatThrownBy { coordinator(off).enqueue(1L) }
            .isInstanceOf(CrawlerDisabledException::class.java)
            .hasMessageContaining("switched off")
    }

    @Test
    fun `a batch of an already-queued run is refused, so nothing is fetched`() {
        assertThatThrownBy { coordinator(off).processBatch(1L) }
            .isInstanceOf(CrawlerDisabledException::class.java)
    }


    @Test
    fun `resuming and retrying are refused, but cancelling an existing run is not`() {
        val run = CrawlRun(supplier = Supplier(name = "S"), status = CrawlRunStatus.CRAWLING, configJson = "{}")
        val runRepo = mockk<CrawlRunRepository>(relaxed = true)
        every { runRepo.findById(any()) } returns Optional.of(run)
        every { runRepo.save(any()) } answers { firstArg() }
        val coord = coordinator(off, runRepo)

        assertThatThrownBy { coord.resume(1L) }.isInstanceOf(CrawlerDisabledException::class.java)
        assertThatThrownBy { coord.retryFailed(1L) }.isInstanceOf(CrawlerDisabledException::class.java)

        // cancel() must stay available: a run queued before the switch was thrown still has to be stoppable.
        coord.cancel(1L)
        assertThat(run.cancellationRequested).isTrue()
    }

    @Test
    fun `the batch job drives nothing while the crawler is off`() {
        val runRepo = mockk<CrawlRunRepository>(relaxed = true)
        val coord = mockk<CrawlCoordinator>(relaxed = true)
        val executor = Executor { it.run() }

        CrawlBatchJob(runRepo, coord, executor, off).driveQueuedRuns()

        verify(exactly = 0) { runRepo.findByStatusIn(any()) }
        verify(exactly = 0) { coord.processBatch(any()) }
    }

    @Test
    fun `the nightly refresh crawls nothing while the crawler is off`() {
        val supplierRepo = mockk<SupplierRepository>(relaxed = true)
        val scrape = mockk<ScrapeService>(relaxed = true)
        val coord = mockk<CrawlCoordinator>(relaxed = true)

        CatalogRefreshJob(supplierRepo, scrape, coord, mockk(relaxed = true), true, off).refresh()

        verify(exactly = 0) { coord.enqueue(any(), any()) }
        verify(exactly = 0) { scrape.runScrapeJobAsync(any()) }
    }

    @Test
    fun `the legacy Playwright path is off too`() {
        val service = ScrapeService(mockk<LlmService>(relaxed = true), throttleMs = 0, crawlerSwitch = off)
        val coord = mockk<CrawlCoordinator>(relaxed = true)
        service.self = service
        service.coordinator = coord

        service.runScrapeJobAsync(7L)

        verify(exactly = 0) { coord.enqueue(any(), any()) }
    }

    @Test
    fun `the crawl API refuses to restart work but still shows and cancels a run`() {
        val runRepo = mockk<CrawlRunRepository>()
        val coord = mockk<CrawlCoordinator>(relaxed = true)
        val run = CrawlRun(supplier = Supplier(name = "S"), status = CrawlRunStatus.PARTIAL, configJson = "{}")
        every { runRepo.findById(any()) } returns Optional.of(run)
        val api = CrawlController(runRepo, coord, off)

        assertThat(api.resume(1L).statusCode.value()).isEqualTo(409)
        assertThat(api.retryFailed(1L).statusCode.value()).isEqualTo(409)
        assertThat(api.getDetail(1L).statusCode.value()).isEqualTo(200)
        verify(exactly = 0) { coord.resume(any()) }
        verify(exactly = 0) { coord.retryFailed(any()) }
    }

    @Test
    fun `turning the switch back on restores the crawler`() {
        val on = CrawlerSwitch(enabled = true)
        on.requireEnabled()   // does not throw
        assertThat(on.enabled).isTrue()
    }
}
