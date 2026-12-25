package com.rfp.service.matching

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.AuditLog
import com.rfp.service.MatchingEngineService
import com.rfp.service.tender.ReviewConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** What a person decided about a line, why, and what to remember of it (§6.8, "Remember this?"). */
data class DecisionRequest(
    /** `product`, `not_found` or `no_bid`. */
    val outcome: String = "product",
    val productId: Long? = null,
    /** Needed when the choice differs from the suggestion. */
    val reason: String? = null,
    val learnScope: String = "none",
    /** For `alias_global`: the words that mean this product; the line's description when left out. */
    val aliasText: String? = null,
    val note: String? = null,
)

/**
 * [status]: `applied`, `no_effect` (kept, but the next match still suggests something else), `pending` (an admin has
 * to confirm) or `conflict` (the phrase already means something else).
 */
data class Learned(val kind: String, val id: Long, val status: String, val message: String)

data class DecisionResult(val outcome: String, val productId: Long?, val verdict: ComplianceVerdict?, val learned: Learned?)

/**
 * Records decisions and turns the ones a person wants remembered into rules and synonyms, deterministically. Nothing
 * here trains a model: the corrections pile up in `correction` for an offline step (§6.8, 3).
 */
@Service
open class CorrectionService(
    private val lineRepo: TenderLineRepository,
    private val productRepo: ProductRepository,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val matchResultRepo: MatchResultRepository,
    private val decisionRepo: MatchDecisionRepository,
    private val correctionRepo: CorrectionRepository,
    private val ruleRepo: MatchRuleRepository,
    private val rules: MatchRuleService,
    private val aliases: MatchAliasService,
    private val matching: MatchingEngineService,
    private val audit: AuditLog,
) {
    private val mapper = ObjectMapper()

    @Transactional
    open fun decide(tender: Tender, lineId: Long, request: DecisionRequest, userId: Long, admin: Boolean): DecisionResult {
        if (tender.status != "done") throw ReviewConflictException("This tender is still being processed")
        val line = lineRepo.findById(lineId).orElse(null)?.takeIf { it.tender.id == tender.id } ?: throw NoSuchElementException("Line $lineId not found")
        require(request.outcome in OUTCOMES) { "'${request.outcome}' is not a decision; use one of ${OUTCOMES.joinToString()}" }
        require((request.outcome == "product") == (request.productId != null)) { "Choose a product, or say that there is none" }
        val chosen = request.productId?.let { offered(tender, it) }
        val result = matchResultRepo.findByLineId(lineId)
        val suggested = result?.product?.id
        val before = decisionRepo.findByLineId(lineId)
        val correction = if (chosen?.id == suggested && request.outcome != "no_bid") null else request.copy(reason = requireNotNull(request.reason) { "Say why the suggestion was changed" })
        // Agreeing with the suggestion can still be worth remembering, for the next tender's sake.
        val why = correction ?: request.takeIf { it.learnScope != "none" }?.copy(reason = request.reason ?: "preference")

        // Learning matches the line again, so on a second decision the result may already be the person's own choice.
        // What the system said the first time is what is judged.
        decisionRepo.save(MatchDecision(
            id = before?.id ?: 0, lineId = lineId, outcome = request.outcome, productId = chosen?.id, userId = userId,
            suggestedProductId = if (before != null) before.suggestedProductId else suggested,
            confidence = if (before != null) before.confidence else result?.confidence,
            route = if (before != null) before.route else result?.let { Route.effective(it.route, line.needsReview) },
            overturned = (if (before != null) before.suggestedProductId else suggested).let { said -> said != null && said != chosen?.id } && request.outcome != "no_bid" && request.reason !in NOT_ABOUT_THE_MATCH,
        ))
        audit.record(userId, "line_decided", "tender_line", lineId, mapOf("outcome" to request.outcome, "productId" to chosen?.id, "suggested" to suggested))
        val learned = why?.let { record(line, suggested, chosen, it, userId, admin) }
        return DecisionResult(request.outcome, chosen?.id, chosen?.let { matching.check(line, listOf(it.id))[it.id] }, learned)
    }

    /** Signs off suggestions as they are. Only the green ones: anything else needs somebody to look at that line. */
    @Transactional
    open fun acceptSuggested(tender: Tender, lineIds: Collection<Long>, userId: Long): Int {
        if (tender.status != "done") throw ReviewConflictException("This tender is still being processed")
        val decided = decisionRepo.findByTenderId(tender.id).map { it.lineId }.toSet()
        val open = matchResultRepo.findByLineTenderId(tender.id).filter { r ->
            r.line.id in lineIds && r.line.id !in decided && r.product != null && Route.effective(r.route, r.line.needsReview) == Route.AUTO_SUGGESTED.code
        }
        open.forEach { decide(tender, it.line.id, DecisionRequest(productId = it.product!!.id), userId, admin = false) }
        return open.size
    }

    /** Takes a decision back. What was learned from it has its own switch. */
    @Transactional
    open fun undo(tender: Tender, lineId: Long, userId: Long) {
        lineRepo.findById(lineId).orElse(null)?.takeIf { it.tender.id == tender.id } ?: throw NoSuchElementException("Line $lineId not found")
        if (decisionRepo.deleteByLineId(lineId) > 0) audit.record(userId, "line_decision_undone", "tender_line", lineId)
    }

    /** Stores one override and applies what is to be remembered. Also used when a product is changed inside a proposal. */
    @Transactional
    open fun record(line: TenderLine, suggested: Long?, chosen: Product?, request: DecisionRequest, userId: Long, admin: Boolean): Learned? {
        val reason = requireNotNull(request.reason) { "Say why the suggestion was changed" }
        require(reason in REASONS) { "'$reason' is not a reason; use one of ${REASONS.joinToString()}" }
        require(request.learnScope in SCOPES) { "'${request.learnScope}' is not a choice; use one of ${SCOPES.joinToString()}" }
        require((request.note?.length ?: 0) <= 1_000) { "The note is too long" }
        val relevant = reason !in NOT_ABOUT_THE_MATCH
        val (rule, alias) = when (request.learnScope) {
            "none" -> null to null
            "alias_global" -> {
                requireNotNull(chosen) { "Only a chosen product can be remembered" }
                // Out of stock or too dear says nothing about what the words mean.
                require(relevant) { "A synonym cannot be learned from price or availability" }
                null to alias(line, chosen, reason, request.aliasText, userId, admin)
            }
            else -> preference(line, requireNotNull(chosen) { "Only a chosen product can be remembered" }, request, userId, admin) to null
        }
        val result = matchResultRepo.findByLineId(line.id)
        val shown = listOfNotNull(result?.product?.id) + mapper.readTree(result?.alternatives ?: "[]").map { it["productId"].asLong() }
        correctionRepo.save(Correction(
            lineId = line.id, suggestedProductId = suggested, chosenProductId = chosen?.id, rejectedProductIds = (shown - setOfNotNull(chosen?.id)).distinct().toTypedArray(),
            lineContext = mapper.writeValueAsString(mapOf("description" to description(line), "raw_text" to line.rawText, "class" to line.productClass?.name, "attributes" to mapper.readTree(line.attributes))),
            outcome = if (chosen == null) request.outcome else "product", reason = reason, learnScope = request.learnScope, note = request.note?.trim()?.ifEmpty { null },
            relevance = relevant, ruleId = rule?.id, aliasId = alias?.id, createdBy = userId,
        ))
        return when {
            rule != null -> effect(line, chosen!!, "rule", rule.id)
            alias == null -> null
            alias.status == MatchAliasService.ACTIVE -> effect(line, chosen!!, "alias", alias.id)
            alias.status == "conflict" -> Learned("alias", alias.id, "conflict", "“${alias.alias}” already means something else. An admin has to decide which it is.")
            else -> Learned("alias", alias.id, "pending", "This applies to everybody's tenders, so an admin has to confirm it first.")
        }
    }

    /**
     * Matches the line, and the tender's other lines with the same words, again with what was just learned. This is
     * the only honest way to say whether it works: a preference never lifts a product over one that complies better.
     */
    private fun effect(line: TenderLine, chosen: Product, kind: String, id: Long): Learned {
        val key = phrase(description(line))
        matching.rematch(line.tender.id, lineRepo.findByTenderId(line.tender.id).filter { it.id == line.id || phrase(description(it)) == key })
        val next = matchResultRepo.findByLineId(line.id)
        if (next?.product?.id == chosen.id) return Learned(kind, id, "applied", "The next match will suggest ${chosen.name}.")
        return Learned(kind, id, "no_effect", "Remembered, but the next match still " +
            (next?.product?.let { "suggests ${it.name}, because it meets more of what the line asks for." } ?: "finds no product, because ${chosen.name} does not meet what the line asks for."))
    }

    /** "Always for this client": the product leads for lines with these words, among products that comply equally. */
    private fun preference(line: TenderLine, chosen: Product, request: DecisionRequest, userId: Long, admin: Boolean): MatchRule {
        val tender = line.tender
        val (ref, priority) = when (request.learnScope) {
            "client" -> requireNotNull(tender.clientRef) { "Say first which client this tender is for" } to 30
            "consultant" -> requireNotNull(tender.consultant) { "Say first who the consultant is" } to 20
            else -> tender.id.toString() to 10
        }
        val whenLine = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf("field" to "description", "op" to "eq", "value" to description(line)))
        val predicate = mapper.writeValueAsString(mapOf("when" to whenLine, "product" to mapOf("field" to "id", "op" to "eq", "value" to chosen.id)))
        val onlyFor = userId.takeIf { !admin }
        val earlier = ruleRepo.findByActiveTrue().filter { r ->
            r.source == "correction" && r.type == "prefer" && r.scope == request.learnScope && r.userId == onlyFor && RuleEngine.same(r.scopeRef, ref) && mapper.readTree(r.predicate)["when"] == whenLine
        }
        earlier.firstOrNull { mapper.readTree(it.predicate) == mapper.readTree(predicate) }?.let { return it }
        // A changed mind replaces what was remembered before; two preferences for the same words would compete.
        earlier.forEach { rules.setActive(it.id, false, userId) }
        return rules.create(RuleDraft(request.learnScope, ref, "prefer", predicate, "Remembered: ${chosen.name}", priority), userId, "correction", onlyFor)
    }

    private fun alias(line: TenderLine, chosen: Product, reason: String, text: String?, userId: Long, admin: Boolean): MatchAlias {
        val words = MatchAliasService.checked(text?.takeIf { it.isNotBlank() } ?: description(line))
        // Words from somewhere else would teach nothing about this line and something unchecked about others.
        require(" $words " in " ${phrase("${description(line)} ${line.rawText}")} ") { "The synonym has to be words from this line" }
        // "It is the wrong kind of thing" teaches the kind, not the one product.
        val classId = chosen.productClass?.id?.takeIf { reason == "wrong_class" }
        return aliases.propose(words, chosen.id.takeIf { classId == null }, classId, userId, admin)
    }

    private fun offered(tender: Tender, productId: Long): Product =
        productRepo.findById(productId).orElse(null)?.takeIf { it.offered && it.supplier.id in tenderSupplierRepo.findSupplierIdsByTenderId(tender.id) }
            ?: throw NoSuchElementException("Product $productId not found")

    companion object {
        val OUTCOMES = listOf("product", "not_found", "no_bid")
        val REASONS = listOf("wrong_class", "attr_mismatch", "preference", "availability", "consultant_req", "price", "other")
        val SCOPES = listOf("none", "tender", "client", "consultant", "alias_global")
        /** §6.8, 4: these do not mean the match was wrong. */
        val NOT_ABOUT_THE_MATCH = setOf("price", "availability")
        fun description(line: TenderLine): String = line.description?.trim()?.ifEmpty { null } ?: line.rawText.trim()
    }
}
