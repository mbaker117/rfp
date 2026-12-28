package com.rfp.service.documents

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.MatchingEngineService
import com.rfp.service.catalog.CatalogAge
import com.rfp.service.catalog.Make
import com.rfp.service.matching.StandIn
import com.rfp.service.matching.Answer
import com.rfp.service.matching.AttributeResult
import com.rfp.service.matching.ComplianceVerdict
import com.rfp.service.tender.TENDER_PROMPT_VERSION
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Gathers what a tender's documents say. Reads only, and asks no model anything. */
@Service
open class DossierAssembler(
    private val lineRepo: TenderLineRepository,
    private val resultRepo: MatchResultRepository,
    private val decisionRepo: MatchDecisionRepository,
    private val productRepo: ProductRepository,
    private val attributeRepo: ProductAttributeRepository,
    private val defRepo: AttributeDefRepository,
    private val documentRepo: DocumentRepository,
    private val matching: MatchingEngineService,
    private val sheetRepo: ProductDatasheetRepository,
    private val letterRepo: DocumentLetterRepository,
    private val templateRepo: DocumentTemplateRepository,
    private val age: CatalogAge = CatalogAge(),
) {
    private val mapper = ObjectMapper()

    /** For a client, with the cover letter. */
    @Transactional
    open fun submission(tender: Tender, setup: DocumentSetup): Dossier = assemble(tender, setup).copy(submission = true).let { d ->
        d.copy(letter = letterRepo.findById(tender.id).orElse(null)?.inDossier(LetterFacts.of(d)), templates = templates(setup.language))
    }

    private fun templates(language: String): List<TemplateRef> {
        val chosen = templateRepo.findByActiveTrueOrderByKindAscLanguageAsc().filter { it.language == language }
        val files = documents(chosen.map { it.documentId })
        return chosen.map { TemplateRef(it.kind, it.documentId, it.name, files.getValue(it.documentId).fileHash) }
    }

    /** A working paper. [chosen]: another choice of product per line, such as a proposal variant's; null for a line it leaves empty. */
    @Transactional
    open fun assemble(tender: Tender, setup: DocumentSetup, chosen: Map<Long, Long?>? = null): Dossier {
        val lines = lineRepo.findByTenderId(tender.id)
        val results = resultRepo.findByLineTenderId(tender.id).associateBy { it.line.id }
        val decisions = decisionRepo.findByTenderId(tender.id).associateBy { it.lineId }
        val picks = lines.associate { line ->
            line.id to when {
                chosen != null -> chosen[line.id]
                line.id in decisions -> decisions.getValue(line.id).productId
                else -> results[line.id]?.product?.id
            }
        }
        val products = productRepo.findAllById(picks.values.filterNotNull().distinct()).associateBy { it.id }
        val sources = Sources(products.keys)
        val sheets = sheetRepo.findFor(products.keys, tender.id).sortedBy { it.tenderId != null }.associateBy { it.productId }     // the tender's own comes last and wins
        val sheetFiles = documents(sheets.values.map { it.documentId })
        val tenderFile = documents(listOfNotNull(tender.documentId)).values.firstOrNull()
        val tenderPlace = SourcePlace(tenderFile?.id, tender.filename, tenderFile?.fileHash)
        return Dossier(
            tenderId = tender.id,
            tenderFile = tenderPlace,
            project = DossierProject(setup.projectName, setup.projectRef, tender.clientRef, tender.consultant, setup.bidder, setup.signatory, setup.language, setup.digits),
            lines = lines.mapIndexed { i, line ->
                val result = results[line.id]
                val decision = decisions[line.id]
                val product = picks[line.id]?.let(products::get)
                val suggested = product != null && product.id == result?.product?.id
                val verdict = product?.let { p -> verdicts(line, p, result.takeIf { suggested }).map { sources.traced(it, p) } }.orEmpty()
                DossierLine(
                    lineId = line.id,
                    lineNo = line.lineNo?.takeIf { it.isNotBlank() } ?: "${i + 1}",
                    description = line.description ?: line.rawText,
                    rawText = line.rawText,
                    qty = line.qty?.stripTrailingZeros(),
                    unit = line.qtyUnit,
                    place = line.sourceAnchor?.let { place(mapper.readTree(it), tenderPlace) },
                    outcome = when {
                        product != null -> Outcome.PRODUCT
                        chosen == null && decision?.outcome == "no_bid" -> Outcome.NO_BID
                        else -> Outcome.NOT_FOUND
                    },
                    product = product?.let { DossierProduct(it.id, it.mpn, it.name, make(it), it.supplier.name, !it.offered, age.oldSince(it.supplier.catalogAsOf)) },
                    verdict = product?.let { lineVerdict(verdict) },
                    results = verdict,
                    reason = result?.reason.takeIf { product == null || suggested },
                    decided = decision != null,
                    needsReview = line.needsReview,
                    alternates = alternates(result, product?.id),
                    // Worked out for the suggested product, so they do not carry over to another one.
                    accessories = if (suggested) mapper.readTree(result!!.accessories).map { DossierAccessory(it["mpn"].asText(), !it["productId"].isNull) } else emptyList(),
                    sheets = product?.let { p ->
                        sheets[p.id]?.let { s -> sheetFiles[s.documentId]?.let { listOf(CutSheet(it.id, it.filename, it.fileHash, s.pageFrom, s.pageTo, "datasheet")) } }
                            ?: if (setup.catalogPages) catalogPages(verdict) else emptyList()
                    }.orEmpty(),
                )
            },
            engineVersion = ComplianceVerdict.ENGINE,
            promptVersion = TENDER_PROMPT_VERSION,
            submission = false,
        )
    }

    /**
     * A suggestion keeps the verdict it was given, the one people saw when they agreed to it: it also knows that the
     * line named the product. Anything else, and a match made before verdicts existed, is judged now.
     */
    private fun verdicts(line: TenderLine, product: Product, suggested: MatchResult?): List<AttributeResult> =
        if (suggested?.engineVersion != null) mapper.readTree(suggested.attributeVerdicts).map(::stored)
        else matching.check(line, listOf(product.id))[product.id]?.results.orEmpty()

    private fun lineVerdict(results: List<DossierResult>): Answer =
        ComplianceVerdict.aggregate(results.map { AttributeResult(it.attr, it.required, it.offered, it.verdict, informational = it.informational) })

    /** The pages the offered values were read from. */
    private fun catalogPages(results: List<DossierResult>): List<CutSheet> = results.mapNotNull { it.source?.place }
        .filter { it.page != null && it.documentId != null && it.file.orEmpty().endsWith(".pdf", ignoreCase = true) }
        .distinctBy { it.documentId to it.page }.sortedWith(compareBy({ it.documentId }, { it.page })).take(CATALOG_PAGES)
        .map { CutSheet(it.documentId!!, it.file!!, it.fileHash.orEmpty(), it.page!!, it.page, "catalog_page") }

    private fun stored(r: JsonNode) = AttributeResult(
        attr = r["attr"].asText(), required = r["required"].asText(), offered = r["offered"]?.takeUnless { it.isNull }?.asText(),
        verdict = Answer.valueOf(r["verdict"].asText()), cause = r["cause"]?.takeUnless { it.isNull }?.asText(),
        provenance = r["provenance"]?.takeUnless { it.isNull }?.asText(),
        safetyCritical = r.path("safety_critical").asBoolean(), informational = r.path("informational").asBoolean(),
    )

    private fun alternates(result: MatchResult?, offered: Long?): List<DossierAlternate> =
        result?.let { mapper.readTree(it.alternatives).toList() }.orEmpty().filter { it["productId"].asLong() != offered }.take(ALTERNATES).map { a ->
            DossierAlternate(a["name"].asText(), a["mpn"]?.takeUnless { it.isNull }?.asText(), a["lineVerdict"]?.takeUnless { it.isNull }?.let { Answer.valueOf(it.asText()) })
        }

    private fun make(p: Product): String {
        val specs = mapper.readTree(p.attributes)
        return listOf("brand", "manufacturer").firstNotNullOfOrNull { specs[it]?.takeIf { v -> v.isTextual }?.asText()?.takeIf { it.isNotBlank() && !Make.isSeries(it, p.mpn, p.name) } } ?: p.supplier.name
    }

    private fun place(anchor: JsonNode, file: SourcePlace) = file.copy(
        page = anchor["page"]?.asInt(), sheet = anchor["sheet"]?.asText(), cell = anchor["cell"]?.asText(),
        row = anchor["row"]?.asInt(), block = anchor["block"]?.asInt(),
    )

    private fun documents(ids: Collection<Long>): Map<Long, Document> = documentRepo.findAllById(ids).associateBy { it.id }

    /** Where the values of [productIds] were read, from `product_attribute`. */
    private inner class Sources(productIds: Collection<Long>) {
        private val rows = attributeRepo.findByProductIdIn(productIds).sortedBy { it.id }
        private val defs = defRepo.findAllById(rows.map { it.attrDefId }.distinct()).associateBy { it.id }
        private val files = documents(rows.mapNotNull { it.sourceDocumentId }.distinct())
        private val byName = rows.groupBy { it.productId }.mapValues { (_, own) -> own.mapNotNull { a -> defs[a.attrDefId]?.let { it.name to a } }.toMap() }
        private val labels = mutableMapOf<Long, Map<String, String>>()

        fun traced(r: AttributeResult, product: Product): DossierResult {
            val own = byName[product.id].orEmpty()
            val source = when {
                r.offered == null -> null
                // The product's own number, name and make are on the page its other values were read from.
                r.attr in IDENTITY -> own[r.attr]?.let(::source) ?: own.values.firstNotNullOfOrNull { a -> source(a)?.takeIf { it.place != null } }
                else -> (own[r.attr] ?: StandIn.of(r.attr)?.let(own::get))?.let(::source)
            }
            return DossierResult(r.attr, label(r.attr, product), signs(r.required), r.offered, r.verdict, r.cause, r.safetyCritical, r.informational, source)
        }

        private fun source(a: ProductAttribute): ValueSource? {
            val file = a.sourceDocumentId?.let(files::get)
            val place = SourcePlace(file?.id, file?.filename, file?.fileHash)
            return when {
                // The person, or the rule for the part number, is the source.
                a.provenance == Provenance.HUMAN || a.provenance == Provenance.DECODER -> ValueSource(a.provenance.name.lowercase(), null)
                file == null -> null
                a.sourceAnchor != null -> ValueSource(a.provenance.name.lowercase(), place(mapper.readTree(a.sourceAnchor), place))
                // A structured feed has no page; the file itself is what can be checked.
                a.provenance == Provenance.FEED || a.provenance == Provenance.CERT_REGISTRY -> ValueSource(a.provenance.name.lowercase(), place)
                else -> null
            }
        }

        private fun label(attr: String, product: Product): String =
            product.productClass?.id?.let { id -> labels.getOrPut(id) { defRepo.findByProductClassId(id).associate { it.name to it.label } }[attr] }
                ?.takeIf { it.isNotBlank() } ?: attr.replace('_', ' ').replaceFirstChar(Char::uppercase)
    }

    private companion object {
        const val ALTERNATES = 3
        const val CATALOG_PAGES = 3
        val IDENTITY = setOf("mpn", "name", "brand")
        fun signs(required: String) = required.replaceFirst(Regex("^>="), "≥ ").replaceFirst(Regex("^<="), "≤ ").replaceFirst(Regex("^([<>])(?=\\S)"), "$1 ")
    }
}
