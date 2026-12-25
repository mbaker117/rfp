package com.rfp.service.documents

import com.rfp.service.matching.Answer
import java.math.BigDecimal
import java.time.LocalDate

/** A made-up dossier with one line of every kind the documents have to deal with. */
object Dossiers {
    val catalog = SourcePlace(7, "catalog.pdf", "c".repeat(64), page = 12)
    private val tenderFile = SourcePlace(3, "boq.xlsx", "a".repeat(64))

    fun result(attr: String, label: String, required: String, offered: String?, verdict: Answer, cause: String? = null, safety: Boolean = false, source: ValueSource? = offered?.let { ValueSource("llm_parse", catalog) }) =
        DossierResult(attr, label, required, offered, verdict, cause, safety, false, source)

    val good = DossierLine(11, "1.1", "MCCB 4P 100A 25kA", "1.1 | MCCB 4P 100A 25kA | 24 | nos", BigDecimal("24"), "nos", tenderFile.copy(sheet = "BOQ", cell = "A5"),
        Outcome.PRODUCT, DossierProduct(101, "NSX100F", "Breaker NSX100F", "Schneider", "Acme", false), Answer.COMPLIANT,
        listOf(result("poles", "Poles", "4", "4", Answer.COMPLIANT), result("breaking_capacity_ka", "Breaking capacity", "≥ 25 kA", "36 kA", Answer.COMPLIANT, safety = true)),
        null, decided = true, needsReview = false,
        alternates = listOf(DossierAlternate("Breaker T1", "T1N", Answer.DEVIATION)), accessories = listOf(DossierAccessory("RH-100", true), DossierAccessory("XX-9", false)))

    val deviating = DossierLine(12, "1.2", "قاطع تيار MCCB بقدرة قطع 50kA", "قاطع | 2", BigDecimal("2.5"), "عدد", tenderFile.copy(sheet = "BOQ", cell = "A6"),
        Outcome.PRODUCT, DossierProduct(102, "NSX100B", "Breaker NSX100B", "Schneider", "Acme", false), Answer.DEVIATION,
        listOf(result("breaking_capacity_ka", "Breaking capacity", "≥ 50 kA", "25 kA", Answer.DEVIATION, "below_requirement", safety = true),
            result("depth_mm", "Depth", "≤ 90 mm", null, Answer.UNVERIFIABLE, "product_missing_attr")),
        "requirements_set_aside", decided = true, needsReview = false)

    val missing = DossierLine(13, "1.3", "=HYPERLINK(\"http://x\")", "strange", null, null, null, Outcome.NOT_FOUND, null, null, emptyList(), "brand_not_carried", decided = true, needsReview = false)
    val unquoted = DossierLine(14, "1.4", "Crane", "Crane", BigDecimal.ONE, "nos", null, Outcome.NO_BID, null, null, emptyList(), null, decided = true, needsReview = false)

    fun dossier(language: String = "en", digits: String = "latin", lines: List<DossierLine> = listOf(good, deviating, missing, unquoted)) = Dossier(
        1, tenderFile, DossierProject("Hospital extension", "T-77", "Ministry", "Dar", "Acme Trading", "R. Salem", language, digits), lines, "m4-1.0", "tender-v2", submission = false)

    fun issue(d: Dossier, revision: Int = 2) = Issue(revision, LocalDate.of(2027, 1, 5), d.blockers().isNotEmpty(), d.hash())
}
