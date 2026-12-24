package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.tender.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service

/**
 * Runs a tender through §5.1: keep the file, read its structure (E1-E2), interpret and check the rows (E3-E4), save
 * the lines, and hand over to matching. The rules live in [com.rfp.service.tender]; this class is the wiring.
 */
@Service
open class TenderExtractionService(
    private val tenderRepo: TenderRepository,
    private val tenderLineRepo: TenderLineRepository,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val supplierRepo: SupplierRepository,
    private val productClassRepo: ProductClassRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val llmService: LlmService,
    private val structureParser: TenderStructureParser,
    private val matchingService: MatchingEngineService,
    private val documentStore: DocumentStore,
    private val windowReader: WindowReader,
    private val scanReader: ScanReader,
    private val llmCallRepo: LlmCallRepository,
    private val schemaService: AttributeSchemaService? = null,
    @Value("\${rfp.tender.chunk-chars:12000}") private val windowChars: Int = 12_000,
    @Value("\${rfp.tender.window-rows:40}") private val windowRows: Int = 40,
    @Value("\${rfp.tender.confidence-floor:0.7}") private val confidenceFloor: Double = LineValidator.DEFAULT_CONFIDENCE_FLOOR,
) {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val log = LoggerFactory.getLogger(javaClass)

    @Async("taskExecutor")
    open fun extract(tenderId: Long, bytes: ByteArray, fileType: String, supplierIds: List<Long>) {
        var tender = tenderRepo.save(tenderRepo.findById(tenderId).orElseThrow().copy(status = "extracting"))
        supplierIds.forEach { sid ->
            tenderSupplierRepo.save(TenderSupplier(id = TenderSupplierId(tenderId, sid), tender = tender, supplier = supplierRepo.getReferenceById(sid)))
        }

        try {
            val (document, _) = documentStore.register(bytes, tender.filename, Document.Kind.TENDER)
            tender = tenderRepo.save(tender.copy(documentId = document.id))
            // Tag the calls so llm_call rolls up to cost per tender (§8.2).
            val extraction = llmService.withTender(tenderId, tender.budgetUsd) {
                runExtraction(tender, structureParser.parse(bytes, fileType, scanReader))
            }
            tenderRepo.save(tender.copy(extractionReport = mapper.writeValueAsString(report(tender, extraction))))
            matchingService.matchAsync(tenderId)
        } catch (e: Exception) {
            tenderRepo.save(tender.copy(status = "failed", extractionReport = mapper.writeValueAsString(mapOf("error" to (e.message ?: e.javaClass.simpleName)))))
            throw e
        }
    }

    fun runExtraction(tender: Tender, structure: TenderStructure): TenderExtraction {
        val classes = productClassRepo.findAll()
        val known = classes.map { pc ->
            KnownClass(pc.name, attrDefRepo.findByProductClassId(pc.id).map { KnownAttribute(it.name, it.datatype, it.canonicalUnit, it.plausibleMin, it.plausibleMax) })
        }
        val extraction = TenderInterpreter(known, windowRows, windowChars, confidenceFloor)
            .interpret(structure, windowReader)
        log.info(
            "Tender {}: {} rows, {} lines ({} for review), {} skipped, {} issue(s), {} call(s)", tender.id, structure.rows.size,
            extraction.lines.size, extraction.lines.count { it.needsReview }, extraction.skipped.size, extraction.issues.size, extraction.calls,
        )

        val classByName = classes.associateBy { it.name }
        extraction.lines.forEachIndexed { index, line -> tenderLineRepo.save(entity(tender, line, classByName[line.className], index)) }
        return extraction
    }

    private fun entity(tender: Tender, line: TenderLineDraft, productClass: ProductClass?, index: Int): TenderLine {
        // A make the tender insists on is a requirement like any other. One it allows a substitute for is not, and
        // comparing it would mark every substitute as a deviation.
        val mandatoryBrand = line.brands.singleOrNull()?.takeIf { it.equalAllowed == false }?.let { mapOf("brand" to it.brand) } ?: emptyMap()
        val required = line.canonical + mandatoryBrand
        // Duplicate spec names were merged per class: use the canonical names products are stored under.
        val attributes = productClass?.let { schemaService?.canonicalize(it.id, required) } ?: required
        return TenderLine(
            tender = tender,
            lineNo = line.lineNo,
            rawText = line.rawText,
            description = line.description,
            qty = line.qty?.value,
            qtyUnit = line.qty?.unit,
            productClass = productClass,
            attributes = mapper.writeValueAsString(attributes),
            status = if (productClass == null) "unclassified" else "extracted",
            position = index + 1,
            sourceAnchor = mapper.writeValueAsString(line.anchor.toMap()),
            extracted = mapper.writeValueAsString(line.toContract()),
            needsReview = line.needsReview,
            reviewReasons = line.reasons.sorted().map { it.code }.toTypedArray(),
        )
    }

    private fun report(tender: Tender, extraction: TenderExtraction): Map<String, Any?> = mapOf(
        // What this tender has cost so far. Calls to a model with no configured price are counted, not guessed at.
        "cost_usd" to llmCallRepo.totalCostForTender(tender.id),
        "unpriced_calls" to llmCallRepo.countUnpricedForTender(tender.id),
        "budget_usd" to tender.budgetUsd,
        "windows" to extraction.windows,
        "calls" to extraction.calls,
        "issues" to extraction.issues.map { mapOf("kind" to it.kind.code, "message" to it.message, "pages" to it.pages) },
        "skipped" to extraction.skipped.map { mapOf("text" to it.row.rawText.take(300), "reason" to it.reason.code, "source" to it.row.anchor.toMap()) },
    )
}
