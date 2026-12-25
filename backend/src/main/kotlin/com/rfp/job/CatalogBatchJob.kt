package com.rfp.job

import com.rfp.repository.CatalogIngestRepository
import com.rfp.service.CatalogIngestService
import com.rfp.service.LlmService
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * Asks once a minute whether a catalog's batch is answered, and goes on with its import. What an import waits for is
 * in the database, so it survives a restart and no thread is held for the hours a batch may take.
 */
@Component
class CatalogBatchJob(private val ingests: CatalogIngestRepository, private val service: CatalogIngestService, private val llm: LlmService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    @SchedulerLock(name = "catalogBatches", lockAtMostFor = "PT10M")
    fun poll() = ingests.findByStatus(CatalogIngestService.WAITING).forEach { ingest ->
        try {
            if ((llm.catalogBatchEnded(ingest.batchId!!) || service.overdue(ingest)) && ingests.claimWaiting(ingest.id) == 1) service.resume(ingest.id)
        } catch (e: Exception) {
            log.warn("Batch {} of import {} could not be looked up: {}", ingest.batchId, ingest.id, e.message)
            // A batch nobody can ask about any more must not hold the import for ever.
            if (service.overdue(ingest) && ingests.claimWaiting(ingest.id) == 1) service.resume(ingest.id)
        }
    }
}
