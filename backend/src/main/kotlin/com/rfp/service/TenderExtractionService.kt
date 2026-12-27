package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.matching.SafetyCritical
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
            log.error("Extracting tender {} failed", tenderId, e)
            tenderRepo.save(tender.copy(status = "failed", extractionReport = mapper.writeValueAsString(mapOf("error" to userMessage(e)))))
            throw e
        }
    }

    fun runExtraction(tender: Tender, structure: TenderStructure): TenderExtraction {
        val classes = productClassRepo.findAll()
        val inUse = if (classes.isEmpty()) emptyMap() else productClassRepo.propertiesInUse(classes.map { it.id }).groupBy({ (it[0] as Number).toLong() }, { it[1] as String })
        val known = classes.map { pc ->
            KnownClass(pc.name, offered(attrDefRepo.findByProductClassId(pc.id), inUse[pc.id].orEmpty().toSet()).map(KnownAttribute::of), schemaService?.otherNames(pc.id).orEmpty()) { phrase ->
                productClassRepo.propertiesStating(pc.id, phrase).map { it[0] as String to it[1] as String }
            }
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

    /**
     * The properties a tender may be read into. A class also defines some that none of its products states, often a second
     * name for one they do (`frame_designation` beside `frame`, `bore_dia_m` beside `bore_dia_in`), and a requirement filed
     * there matches nothing. One a person insists on stays, and so does everything while the class has no products. A safety
     * matter stays too, unless the products state the same thing in another unit: under a name of the model's own it might
     * not be recognised as one.
     */
    private fun offered(defs: List<AttributeDef>, inUse: Set<String>): List<AttributeDef> =
        if (inUse.isEmpty()) defs else inUse.map(LineValidator::stem).toSet().let { stated ->
            defs.filter { it.name in inUse || it.required || it.safetyCritical ?: (SafetyCritical.byName(it.name) && LineValidator.stem(it.name) !in stated) }
        }

    private fun entity(tender: Tender, line: TenderLineDraft, productClass: ProductClass?, index: Int): TenderLine {
        val attributes = MatcherView.of(line.canonical, line.brands, productClass, schemaService)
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

    /** What the uploader is told. Exception texts can name hosts, tables or keys, so those go to the log only. */
    private fun userMessage(e: Exception): String = when (e) {
        is UnsupportedFileTypeException -> "This file type is not supported."
        is LlmException, is java.io.IOException -> "The AI service could not complete the request. The server log has the reason."
        is IllegalArgumentException -> "The file could not be opened. It may be damaged or protected by a password."
        else -> "An unexpected error occurred. The server log has the reason."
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
