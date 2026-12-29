package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.matching.*
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Why a line has no product, or why the one it has needs a person. Stored in `match_result.reason`. */
enum class MatchReason {
    /** The tender insists on a make none of the chosen suppliers offer. */
    BRAND_NOT_CARRIED,
    /** Nothing meets the requirements, even after setting aside those that may be. */
    NO_COMPLIANT_PRODUCT,
    /** The class is right and the suppliers offer nothing in it. */
    NO_PRODUCT_IN_CLASS,
    /** A rule somebody wrote rules out every product there is. */
    RULED_OUT,
    /** Nobody could say what kind of product the line asks for. */
    CLASS_UNCERTAIN,
    /** Shown although it misses requirements; they are listed in `relaxations`. */
    REQUIREMENTS_SET_ASIDE,
    /** The line states nothing that could be checked. */
    NOTHING_TO_CHECK,
    /** The tender names this product, and it differs from what the tender asks of it. */
    NAMED_PRODUCT_DEVIATES,
    /** The tender names this product, and the catalog does not state everything the tender asks of it. */
    NAMED_PRODUCT_UNCONFIRMED,
    /** Products comply on paper, but the model that compared them would stand behind none. */
    NO_CONFIDENT_CHOICE;

    val code: String get() = name.lowercase()
}

/**
 * Matches tender lines to products (§6). The database decides what satisfies a requirement ([HardFilter]); this class
 * turns its answers into one result per line. No model takes part in whether a product complies.
 */
@Service
open class MatchingEngineService(
    private val tenderRepo: TenderRepository,
    private val tenderLineRepo: TenderLineRepository,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val productRepo: ProductRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val matchResultRepo: MatchResultRepository,
    private val productPriceRepo: ProductPriceRepository,
    private val index: MatchIndex,
    private val filter: HardFilter,
    private val retriever: ProductRetriever,
    private val reranker: Reranker,
    private val scoper: ClassScoper,
    private val checker: ComplianceChecker,
    private val classRepo: ProductClassRepository,
    private val ruleEngine: RuleEngine,
    private val aliases: MatchAliasService,
    private val weights: ConfidenceProperties,
    private val llmService: LlmService,
) {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    @Async("taskExecutor")
    @Transactional
    open fun matchAsync(tenderId: Long) {
        val tender = tenderRepo.findById(tenderId).orElseThrow()
        if (tender.status == "matching" || tender.status == "done") return
        val supplierIds = tenderSupplierRepo.findSupplierIdsByTenderId(tenderId)
        tenderRepo.save(tender.copy(status = "matching"))
        try {
            matchTender(tender, supplierIds)
            tenderRepo.save(tender.copy(status = "done"))
        } catch (e: Exception) {
            tenderRepo.save(tender.copy(status = "failed"))
            throw e
        }
    }

    fun matchTender(tender: Tender, supplierIds: List<Long>) = matchLines(tender, tenderLineRepo.findByTenderId(tender.id), supplierIds)

    /** Matches single lines again after a person changed them, leaving every other line's result alone. */
    @Transactional
    open fun rematch(tenderId: Long, lines: List<TenderLine>) =
        matchLines(tenderRepo.findById(tenderId).orElseThrow(), lines, tenderSupplierRepo.findSupplierIdsByTenderId(tenderId))

    /** How any product answers [line], judged exactly as the matcher would. A product that does not exist is left out. */
    @Transactional
    open fun check(line: TenderLine, productIds: Collection<Long>): Map<Long, ComplianceVerdict> {
        val products = productRepo.findAllById(productIds)
        index.refresh(line.tenantId, products.map { it.supplier.id }.distinct(), null)
        val classId = line.productClass?.id ?: matchResultRepo.findByLineId(line.id)?.product?.productClass?.id ?: products.firstNotNullOfOrNull { it.productClass?.id }
        // A product of another class is asked in the words of its own, as it was when the matcher found it.
        return products.groupBy { p -> p.productClass?.id?.takeIf { it != classId } }.map { (other, group) ->
            checker.check(line.tenantId, line.id, requirementsOf(line, listOfNotNull(classId, other), other), group.map { it.id })
        }.fold(emptyMap()) { all, some -> all + some }
    }

    /** Which of [productIds] a rule rules out for [line]. A person may still choose one, and should know. */
    @Transactional(readOnly = true)
    open fun ruledOut(line: TenderLine, productIds: Collection<Long>): Set<Long> {
        val rules = ruleEngine.forTender(line.tender).forLine(searchText(line), CorrectionService.description(line), mapper.readValue(line.attributes), listOfNotNull(line.productClass))
        return productIds.toSet() - rules.allowed(productIds.distinct().map { Candidate(it, emptyList()) }).map { it.productId }.toSet()
    }

    private fun matchLines(tender: Tender, lines: List<TenderLine>, supplierIds: List<Long>) {
        // Any line without a trusted class may be looked for in the whole catalog, so all of it has to be current.
        index.refresh(tender.tenantId, supplierIds, null)
        // Tagged with the tender, so that its budget covers matching as well as reading (§5.3).
        llmService.withTender(tender.id, tender.budgetUsd) {
            val taught = Taught(ruleEngine.forTender(tender), aliases.active())
            val outcomes = lines.map { it to outcomeFor(it, Scope(tender.tenantId, supplierIds, emptyList()), taught) }
            val orders = reranker.rerank(outcomes.mapNotNull { (line, outcome) -> cards(line, outcome) })
            outcomes.forEach { (line, outcome) -> save(line, reordered(outcome, orders[line.id]), supplierIds) }
        }
    }

    /** Only products on the same rung are compared: no sentence can lift one that fails more above one that fails less. */
    private fun cards(line: TenderLine, outcome: Outcome): RerankRequest? {
        val peers = outcome.peers.take(Reranker.CARDS)
        if (peers.size < 2) return null
        val products = productRepo.findAllById(peers.map { it.productId }).associateBy { it.id }
        val specs = index.values(products.keys)
        return RerankRequest(line.id, searchText(line), peers.mapNotNull { peer ->
            products[peer.productId]?.let { Card(it.id, specs[it.id]?.get("brand"), it.mpn, it.name, specs[it.id].orEmpty() - NOT_ON_CARDS, peer.relaxations) }
        })
    }

    private fun reordered(outcome: Outcome, order: RerankResult?): Outcome {
        if (order == null) return outcome
        val place = order.order.withIndex().associate { (i, id) -> id to i }
        val justRight = (outcome.excess[outcome.peers.first().productId] ?: 0) == 0
        // A preference somebody wrote down outranks the model's, among products that comply equally.
        val peers = outcome.peers.sortedWith(compareBy<Candidate> { outcome.preferred.indexOf(it.productId).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
            // Nor does its opinion put a larger product before one that is just right, unless the line names the larger one.
            .thenBy { justRight && (outcome.excess[it.productId] ?: 0) > 0 }.thenBy { place[it.productId] ?: Int.MAX_VALUE })
        val best = peers.first()
        val ids = peers.map { it.productId }.toSet()
        return outcome.copy(
            best = best,
            status = if (order.abstained) PARTIAL else outcome.status,
            reason = if (order.abstained) MatchReason.NO_CONFIDENT_CHOICE else outcome.reason,
            alternatives = (peers.drop(1) + outcome.alternatives.filter { it.productId !in ids }).take(MAX_ALTERNATIVES),
            explanation = order.reasons[best.productId],
            rerankFailed = order.failed,
            rerank = when {
                order.abstained -> 0.0
                order.failed -> null
                order.order.first() == outcome.peers.first().productId -> 1.0
                else -> DISAGREED
            },
        )
    }

    /** What people have taught, read once per run. */
    private class Taught(val rules: TenderRules, val phrases: KnownPhrases)

    /** What was decided for a line, before it is written down. */
    private data class Outcome(
        val best: Candidate?,
        val status: String,
        val reason: MatchReason? = null,
        val alternatives: List<Candidate> = emptyList(),
        val requirements: List<Requirement> = emptyList(),
        /** What in the line names the product, when something does. */
        val named: Named? = null,
        /** [best] and every product as good as it on paper, in retrieval order. */
        val peers: List<Candidate> = emptyList(),
        val explanation: String? = null,
        val rerankFailed: Boolean = false,
        val rules: LineRules? = null,
        val preferred: List<Long> = emptyList(),
        /** How much more than was asked each peer is. */
        val excess: Map<Long, Int> = emptyMap(),
        val classConfidence: Double? = null,
        val margin: Double? = null,
        val rerank: Double? = null,
    )

    private fun outcomeFor(line: TenderLine, everything: Scope, taught: Taught): Outcome {
        val attributes: Map<String, Any?> = mapper.readValue(line.attributes)
        named(line, attributes, everything, taught.phrases)?.let { (product, words) ->
            val rules = taught.rules.forLine(searchText(line), CorrectionService.description(line), attributes, listOfNotNull(product.productClass))
            // A rule against the very product the line names leaves the line to be matched like any other.
            if (rules.allowed(listOf(Candidate(product.id, emptyList()))).isNotEmpty())
                return namedOutcome(product, words, everything, requirementsOf(line, listOfNotNull(product.productClass?.id))).copy(rules = rules)
        }
        val text = searchText(line)
        val classes = scoper.scope(everything.tenantId, everything.supplierIds.toList(), line, text, attributes.keys, taught.phrases.productClass(text))
        val scope = everything.copy(classIds = classes.classIds,
            productIds = if (classes.classIds.isEmpty()) retriever.search(everything.tenantId, everything.supplierIds, text) else null)
        val byId = classRepo.findAllById(classes.classIds).associateBy { it.id }
        val rules = taught.rules.forLine(text, CorrectionService.description(line), attributes, classes.classIds.mapNotNull(byId::get))
        val requirements = requirementsOf(line, classes.classIds)
        val outcome = choose(line, scope, requirements, rules).copy(rules = rules, classConfidence = classes.confidence)
        if (classes.certain && !classes.confirmed && (outcome.reason in NOTHING_FITS || outcome.reason == MatchReason.REQUIREMENTS_SET_ASIDE))
            broader(line, scope, outcome, attributes, taught)?.let { return it }
        if (classes.certain && !classes.confirmed && outcome.reason in NOTHING_FITS)
            elsewhere(line, scope, requirements, attributes, taught)?.let { return it }
        // Without a class nobody has checked that this is even the right kind of thing, so it is not called matched.
        return if (classes.certain) outcome
        // And with nothing to check either, the nearest text is a suggestion and not an answer.
        else if (outcome.requirements.isEmpty()) Outcome(null, NOT_FOUND, MatchReason.CLASS_UNCERTAIN,
            (listOfNotNull(outcome.best) + outcome.alternatives).take(MAX_ALTERNATIVES), rules = rules)
        else outcome.copy(status = if (outcome.best == null) NOT_FOUND else PARTIAL, reason = MatchReason.CLASS_UNCERTAIN)
    }

    /**
     * A special class is often only part of the catalog's things of that kind: some RK1 fuses are in `Class RK1 Fuse` and the
     * rest in `Fuse`. When the special one has nothing that answers everything, the class its name ends with is searched too.
     * A product there counts only if it is confirmed to be the special kind (a flange-mount bearing is not found among plain
     * ones), and only if it answers more than [found] does.
     */
    private fun broader(line: TenderLine, scope: Scope, found: Outcome, attributes: Map<String, Any?>, taught: Taught): Outcome? {
        val read = classRepo.findById(scope.classIds.first()).orElse(null) ?: return null
        val words = read.name.trim().split(Regex("\\s+"))
        fun setAside(o: Outcome) = o.best?.answers?.count { it != Answer.COMPLIANT } ?: Int.MAX_VALUE
        return (1 until words.size).mapNotNull { n ->
            val general = classRepo.findByNameIgnoreCase(words.drop(n).joinToString(" "))?.takeIf { it.id !in scope.classIds } ?: return@mapNotNull null
            val rules = taught.rules.forLine(searchText(line), CorrectionService.description(line), attributes, listOf(read, general))
            val outcome = choose(line, scope.copy(classIds = listOf(general.id)), requirementsOf(line, scope.classIds + general.id, general.id), rules)
            val best = outcome.best ?: return@mapNotNull null
            val confirmed = outcome.requirements.zip(best.answers).filter { it.second == Answer.COMPLIANT }.flatMap { (r, _) -> tokens(r.value.txt) + if (r.stated == true) tokens(r.name) else emptySet() }.toSet()
            outcome.copy(rules = rules, classConfidence = found.classConfidence).takeIf { confirmed.containsAll(tokens(words.take(n).joinToString(" ")) - KIND_WORDS) }
        }.minByOrNull(::setAside)?.takeIf { setAside(it) < setAside(found) }
    }

    private fun tokens(text: String): Set<String> = text.lowercase().split(Regex("[^\\p{L}\\d]+")).filter { it.isNotEmpty() }.toSet()

    /**
     * A second place to look when nothing in the class the line was read as fits: a class whose products state the very code
     * the line asks for. More than half of the line has to be confirmed there, and it is never called matched, because
     * nobody has said that this is the kind of product meant.
     */
    private fun elsewhere(line: TenderLine, scope: Scope, requirements: List<Requirement>, attributes: Map<String, Any?>, taught: Taught): Outcome? {
        val found = index.classesStating(scope, requirements)
        val classes = classRepo.findAllById(found).associateBy { it.id }
        return found.mapNotNull(classes::get).mapNotNull { other ->
            val rules = taught.rules.forLine(searchText(line), CorrectionService.description(line), attributes, listOf(other))
            choose(line, scope.copy(classIds = listOf(other.id)), requirementsOf(line, scope.classIds + other.id, other.id), rules).copy(rules = rules)
        }.filter { it.best != null && it.best.compliant >= 2 && it.best.compliant * 2 > it.best.answers.size }.maxByOrNull { it.best!!.compliant }
            ?.copy(status = PARTIAL, reason = MatchReason.CLASS_UNCERTAIN, classConfidence = 0.0)
    }

    /** [other]: a class besides the one the line was read as, whose products may call the same property something else. */
    private fun requirementsOf(line: TenderLine, classIds: Collection<Long>, other: Long? = null): List<Requirement> {
        // The first class is the one that was chosen, so its definitions win where two classes share a name.
        val defs = classIds.reversed().flatMap { attrDefRepo.findByProductClassId(it) }.associateBy { it.name }
        val stated: Map<String, Any?> = mapper.readValue(line.attributes)
        val inWords = other?.let { index.wordsIn(it, stated) }.orEmpty()
        val today = PropertyNames.keepingVoltages(index.renamed(classIds, stated.keys - defs.keys).filterValues { it !in stated })
        // A line read before two names were merged says the voltage in a name that no product has any more.
        val voltage = today.filterValues { PropertyNames.breakingVoltage(it) == null }.keys.mapNotNull(PropertyNames::breakingVoltage).distinct().singleOrNull()
            ?.let { PropertyNames.voltageProperty(defs.keys) to it }?.takeIf { it.first !in stated }
        val attributes = stated.entries.associate { (name, value) -> inWords[name] ?: (name to respelled(defs[today[name] ?: name], value)) } + listOfNotNull(voltage)
        return Requirement.of(attributes, line.extracted?.let(mapper::readTree), defs, today + other?.let { index.namesIn(it, attributes) }.orEmpty())
    }

    /** The class's spelling of a value, which may have been settled after the line was read. */
    private fun respelled(def: AttributeDef?, value: Any?): Any? {
        if (def == null || value !is String || def.valueAliases.isBlank() || def.valueAliases == "{}") return value
        return mapper.readValue<Map<String, String>>(def.valueAliases).entries.firstOrNull { it.key.trim().equals(value.trim(), ignoreCase = true) }?.value ?: value
    }

    private fun choose(line: TenderLine, scope: Scope, stated: List<Requirement>, rules: LineRules): Outcome {
        val makes = if (stated.any { it.op == Requirement.BRAND }) emptyList() else rules.lockedMakes(line.extracted?.let(mapper::readTree))
        val locked = makes.singleOrNull()?.let { make -> IndexValue.of(Requirement.BRAND, make)?.let { Requirement(Requirement.BRAND, Requirement.BRAND, it, make, fixed = true) } }
        val (informational, requirements) = (stated + listOfNotNull(locked)).partition { it.informational }
        val brand = requirements.firstOrNull { it.op == Requirement.BRAND }
        val offered = filter.pool(scope, requirements)
        val kept = rules.allowed(offered)
        // Several makes, any of which will do, and nothing else.
        val pool = if (makes.size > 1) rules.ofMake(kept, makes) else kept
        return when {
            offered.isEmpty() -> Outcome(null, NOT_FOUND, MatchReason.NO_PRODUCT_IN_CLASS)
            kept.isEmpty() -> Outcome(null, NOT_FOUND, MatchReason.RULED_OUT)
            pool.isEmpty() -> Outcome(null, NOT_FOUND, MatchReason.BRAND_NOT_CARRIED, nearest(kept, requirements), requirements + informational)
            // Never a silent substitute: other makes are shown, each marked as not the make that was asked for.
            brand != null && !filter.carries(scope, brand.value.txt) ->
                Outcome(null, NOT_FOUND, MatchReason.BRAND_NOT_CARRIED, nearest(pool, requirements), requirements + informational)
            else -> {
                var margin = 0.0
                val rung = RelaxationLadder.climb(pool, requirements)
                val preferred = rules.preferred(rung.map { it.productId })
                val excess = index.excess(rung.map { it.productId }, requirements)
                val chosen = retriever.order(scope.tenantId, searchText(line), rung, preferred, excess = excess).also { margin = it.margin }.order
                val best = chosen.firstOrNull() ?: return Outcome(null, NOT_FOUND, MatchReason.NO_COMPLIANT_PRODUCT, nearest(pool, requirements), requirements + informational)
                val others = (chosen.drop(1) + nearest(pool, requirements).filter { c -> chosen.none { it.productId == c.productId } }).take(MAX_ALTERNATIVES)
                val reason = when {
                    best.relaxations.isNotEmpty() -> MatchReason.REQUIREMENTS_SET_ASIDE
                    requirements.isEmpty() -> MatchReason.NOTHING_TO_CHECK
                    else -> null
                }
                Outcome(best, if (reason == null) MATCHED else PARTIAL, reason, others, requirements + informational, peers = chosen, preferred = preferred, margin = margin, excess = excess)
            }
        }
    }

    /** What the line says, make and model included: the description leaves those out. */
    private fun searchText(line: TenderLine): String = listOfNotNull(line.description, line.rawText.takeIf { it != line.description }).joinToString(" ")

    /** The product the line names outright, by its part number, by its full name or by words somebody taught. */
    private fun named(line: TenderLine, attributes: Map<String, Any?>, scope: Scope, phrases: KnownPhrases): Pair<Product, Named>? {
        // Only when it is one product: catalog names are generic, and picking the first of five "NSX breaker" is a guess.
        fun offered(products: List<Product>) = products.filter { it.offered }.singleOrNull()
        val name = line.description?.trim()?.takeIf { it.isNotEmpty() }
        return listOfNotNull(attributes["mpn"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }, name).firstNotNullOfOrNull { text ->
            offered(productRepo.findBySupplierIdInAndIsStaleAndMpnIgnoreCase(scope.supplierIds.toList(), false, text))?.let { it to Named(text) }
        } ?: name?.let { offered(productRepo.findBySupplierIdInAndIsStaleAndNameIgnoreCase(scope.supplierIds.toList(), false, it))?.let { p -> p to Named(it) } }
            ?: phrases.product(searchText(line))?.let { (id, words) -> offered(productRepo.findAllById(listOf(id)).filter { it.supplier.id in scope.supplierIds })?.let { it to Named(words, byAlias = true) } }
    }

    /** Naming a product settles which one, not whether it is what the rest of the line describes. */
    private fun namedOutcome(product: Product, words: Named, scope: Scope, requirements: List<Requirement>): Outcome {
        val reason = when (checker.check(scope.tenantId, 0, requirements, listOf(product.id), words)[product.id]?.lineVerdict) {
            Answer.COMPLIANT -> null
            Answer.DEVIATION -> MatchReason.NAMED_PRODUCT_DEVIATES
            else -> MatchReason.NAMED_PRODUCT_UNCONFIRMED
        }
        return Outcome(Candidate(product.id, emptyList()), if (reason == null) MATCHED else PARTIAL, reason, requirements = requirements, named = words)
    }

    private fun rank(candidates: List<Candidate>) = candidates.sortedWith(compareByDescending<Candidate> { it.compliant }.thenBy { it.productId })

    /** The closest products whatever they fail, with every failure listed. For the alternatives panel only. */
    private fun nearest(pool: List<Candidate>, requirements: List<Requirement>): List<Candidate> = rank(pool)
        .filter { requirements.isEmpty() || it.compliant * 100 >= requirements.size * RelaxationLadder.MIN_COMPLIANT_PCT }
        .take(MAX_ALTERNATIVES)
        .map { c -> c.copy(relaxations = c.answers.mapIndexedNotNull { i, a -> requirements[i].name.takeIf { a != Answer.COMPLIANT } }) }

    // ------------------------------------------------------------------ writing

    private fun save(line: TenderLine, outcome: Outcome, supplierIds: List<Long>) {
        val shown = listOfNotNull(outcome.best) + outcome.alternatives
        val products = productRepo.findAllById(shown.map { it.productId }).associateBy { it.id }
        val prices = productPriceRepo.findAllById(outcome.alternatives.map { it.productId }).associateBy { it.productId }
        val verdicts = checker.check(line.tenantId, line.id, outcome.requirements, shown.map { it.productId }, outcome.named)
        val best = outcome.best?.let { verdicts[it.productId] }

        outcome.best?.let { outcome.rules?.chose(it.productId) }
        val accessories = outcome.best?.let { outcome.rules?.accessories(it.productId, line.tenantId, supplierIds) }.orEmpty()

        val signals = best?.let {
            ConfidenceSignals(it.score / 100.0, outcome.classConfidence, outcome.margin, outcome.rerank,
                taught = 1.0.takeIf { outcome.named != null || outcome.best.productId in outcome.preferred })
        }
        val confidence = signals?.let { MatchConfidence.of(it, weights) } ?: 0.0
        val route = MatchConfidence.route(best != null, outcome.status == MATCHED, best?.lineVerdict, confidence, complete = accessories.none { it.productId == null }, weights)

        // Upsert: one result per line, so a repeated match replaces the row instead of adding one.
        matchResultRepo.save(MatchResult(
            id = matchResultRepo.findByLineId(line.id)?.id ?: 0L,
            line = line,
            product = outcome.best?.let { products[it.productId] },
            matchType = outcome.best?.let { if (outcome.named != null) "exact" else "spec" },
            score = best?.score ?: 0,
            attributeVerdicts = mapper.writeValueAsString(best?.results.orEmpty()),
            status = outcome.status,
            reason = outcome.reason?.code,
            relaxations = outcome.best?.relaxations.orEmpty().toTypedArray(),
            explanation = outcome.explanation,
            rerankFailed = outcome.rerankFailed,
            lineVerdict = best?.lineVerdict?.name,
            engineVersion = best?.engineVersion,
            rulesApplied = mapper.writeValueAsString(outcome.rules?.log.orEmpty()),
            accessories = mapper.writeValueAsString(accessories),
            confidence = signals?.let { confidence.toFloat() },
            confidenceSignals = signals?.let(mapper::writeValueAsString),
            route = route.code,
            alternatives = mapper.writeValueAsString(outcome.alternatives.mapNotNull { alt ->
                val product = products[alt.productId] ?: return@mapNotNull null
                val price = prices[alt.productId]
                val stored: Map<String, Any?> = mapper.readValue(product.attributes)
                mapOf(
                    "productId" to alt.productId,
                    "name" to product.name,
                    "mpn" to product.mpn,
                    "score" to (verdicts[alt.productId]?.score ?: 0),
                    "attributeVerdicts" to verdicts[alt.productId]?.results.orEmpty(),
                    "lineVerdict" to verdicts[alt.productId]?.lineVerdict,
                    "relaxations" to alt.relaxations,
                    "price" to price?.price,
                    "currency" to (price?.currency ?: "JOD"),
                    "description" to (stored["description"] as? String),
                    "manualLink" to (stored["manualLink"] as? String),
                    "supplierName" to product.supplier.name
                )
            })
        ))
    }

    private companion object {
        const val MATCHED = "matched"
        const val PARTIAL = "partial"
        const val NOT_FOUND = "not_found"
        const val MAX_ALTERNATIVES = 5
        /** Words of a class name that say nothing about the thing. */
        val KIND_WORDS = setOf("class", "type", "series", "ul")
        val NOTHING_FITS = setOf(MatchReason.NO_COMPLIANT_PRODUCT, MatchReason.NO_PRODUCT_IN_CLASS)
        /** The model put another product first than the words did: usable, and less sure than agreement. */
        const val DISAGREED = 0.5
        /** The first two are on the card already; the others are long and say nothing about fit. No price is stored here. */
        val NOT_ON_CARDS = setOf("brand", "mpn", "item_no", "description", "manualLink", "price", "currency")
    }
}
