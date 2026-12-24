package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service

@Service
open class TenderExtractionService(
    private val tenderRepo: TenderRepository,
    private val tenderLineRepo: TenderLineRepository,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val supplierRepo: SupplierRepository,
    private val productClassRepo: ProductClassRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val llmService: LlmService,
    private val unitService: UnitNormalizationService,
    private val docParser: DocumentParsingService,
    private val matchingService: MatchingEngineService,
    private val schemaService: AttributeSchemaService? = null,
    /** Characters of tender text per extraction call; pages are kept whole, as in catalog ingest. */
    @Value("\${rfp.tender.chunk-chars:12000}") private val chunkChars: Int = 12_000
) {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val log = LoggerFactory.getLogger(javaClass)

    @Async("taskExecutor")
    open fun extract(tenderId: Long, bytes: ByteArray, fileType: String, supplierIds: List<Long>) {
        val tender = tenderRepo.findById(tenderId).orElseThrow()
        tenderRepo.save(tender.copy(status = "extracting"))

        supplierIds.forEach { sid ->
            tenderSupplierRepo.save(TenderSupplier(
                id = TenderSupplierId(tenderId, sid),
                tender = tender,
                supplier = supplierRepo.getReferenceById(sid)
            ))
        }

        try {
            val rawText = docParser.extractText(bytes, fileType)
            // Tag the calls so llm_call rolls up to cost per tender (§8.2).
            llmService.withTender(tenderId, tender.budgetUsd) { runExtraction(tender, rawText) }
            // C6: chain extraction → matching automatically
            matchingService.matchAsync(tenderId)
        } catch (e: Exception) {
            tenderRepo.save(tender.copy(status = "failed"))
            throw e
        }
    }

    /**
     * Reads the whole document, a window at a time. A tender is the one input where losing a line is the worst
     * possible failure — the line is simply absent from the proposal — so the text is split the way catalog
     * pages are (whole pages, packed to [chunkChars]) and every window is extracted. A window that fails fails
     * the extraction: a loud failure beats a quietly short tender.
     */
    fun runExtraction(tender: Tender, rawText: String) {
        val allClasses = productClassRepo.findAll()
        val knownClasses = allClasses.map { pc ->
            com.rfp.dto.ClassSchema(pc.name, attrDefRepo.findByProductClassId(pc.id).map {
                com.rfp.dto.AttrSchema(it.name, it.datatype, it.canonicalUnit)
            })
        }

        val windows = CatalogChunker.chunk(rawText, chunkChars)
        if (windows.size > 1) log.info("Tender {} spans {} window(s) of up to {} characters", tender.id, windows.size, chunkChars)
        val lines = windows.flatMap { window -> llmService.parseTenderLines(window, knownClasses) }
        lines.forEachIndexed { idx, line ->
            val productClass = productClassRepo.findByNameIgnoreCase(line.className)
            val defs = productClass?.let { attrDefRepo.findByProductClassId(it.id) } ?: emptyList()
            // Duplicate spec names were merged per class: use the canonical names products are stored under.
            val requiredAttrs = productClass?.let { schemaService?.canonicalize(it.id, line.attributes) } ?: line.attributes
            val normalizedAttrs = unitService.normalizeAttributes(requiredAttrs, defs)
            val attrsJson = mapper.writeValueAsString(normalizedAttrs)

            tenderLineRepo.save(TenderLine(
                tender = tender,
                lineNo = (idx + 1).toString(),
                rawText = line.description,
                description = line.description,
                qty = line.qty,
                qtyUnit = line.qtyUnit,
                productClass = productClass,
                attributes = attrsJson,
                status = if (productClass == null) "unclassified" else "extracted"
            ))
        }
    }
}
