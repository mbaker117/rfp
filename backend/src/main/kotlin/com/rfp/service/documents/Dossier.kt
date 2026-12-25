package com.rfp.service.documents

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.kotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.service.matching.Answer
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.LocalDate

/** Raise it when the same dossier would give other files. */
const val DOCUMENTS_VERSION = "docs-4"

/** A place in a file somebody can open and look at. */
data class SourcePlace(
    val documentId: Long?, val file: String?, val fileHash: String?,
    val page: Int? = null, val sheet: String? = null, val cell: String? = null, val row: Int? = null, val block: Int? = null,
)

/** Where an offered value comes from. [place] is null for a value that needs none: a person or a part-number rule stated it. */
data class ValueSource(val provenance: String, val place: SourcePlace?)

data class DossierResult(
    val attr: String, val label: String, val required: String, val offered: String?,
    val verdict: Answer, val cause: String?, val safety: Boolean, val informational: Boolean,
    /** Null when a value is offered and nobody can say where it was read. Rule 4: such a value is never submitted. */
    val source: ValueSource?,
) {
    @get:JsonIgnore val untraced: Boolean get() = offered != null && source == null
}

data class DossierProduct(val id: Long, val mpn: String?, val name: String, val make: String, val supplier: String, val withdrawn: Boolean,
    /** When the supplier's catalog was last checked, stated only when that is too long ago (§6.5). */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val catalogChecked: LocalDate? = null,
)

/** [name] and [mpn] only: which of these to offer is for a person, and a price is never shown here. */
data class DossierAlternate(val name: String, val mpn: String?, val verdict: Answer?)

/** Something that has to be ordered with the product; [offered] by one of the tender's suppliers or not. */
data class DossierAccessory(val mpn: String, val offered: Boolean)

/** Pages of a file that show the product: its data sheet, or the catalog page it is on. */
data class CutSheet(val documentId: Long, val file: String, val fileHash: String, val from: Int, val to: Int, /** `datasheet` or `catalog_page`. */ val kind: String)

enum class Outcome { PRODUCT, NOT_FOUND, NO_BID }

data class DossierLine(
    val lineId: Long, val lineNo: String, val description: String, val rawText: String,
    val qty: BigDecimal?, val unit: String?, val place: SourcePlace?,
    val outcome: Outcome, val product: DossierProduct?, val verdict: Answer?, val results: List<DossierResult>,
    /** `MatchReason` code: why there is no product, or why this one needs a person. */
    val reason: String?,
    val decided: Boolean, val needsReview: Boolean,
    val alternates: List<DossierAlternate> = emptyList(),
    val accessories: List<DossierAccessory> = emptyList(),
    val sheets: List<CutSheet> = emptyList(),
)

data class DossierProject(
    val name: String?, val reference: String?, val client: String?, val consultant: String?, val bidder: String?, val signatory: String?,
    val language: String, val digits: String,
)

/** The company's layout a document is printed in; [fileHash] makes it part of what a revision is made from. */
data class TemplateRef(val kind: String, val documentId: Long, val name: String, val fileHash: String)

/** [current]: nothing the letter speaks of has changed since it was approved. */
data class DossierLetter(val body: String, val approved: Boolean, val current: Boolean)

/** Something that keeps the documents a draft, with the lines it concerns. */
data class Blocker(val code: String, val lines: List<String> = emptyList())

/**
 * Everything the documents of one tender say, taken at one moment (§7). The files are made from this and from nothing
 * else, so the same dossier gives the same bytes, and there is one place where "what do we offer for this line" is
 * answered. It carries no price: the quote's price column is for a person to fill.
 */
data class Dossier(
    val tenderId: Long, val tenderFile: SourcePlace, val project: DossierProject, val lines: List<DossierLine>,
    val engineVersion: String, val promptVersion: String, val documentsVersion: String = DOCUMENTS_VERSION,
    val letter: DossierLetter? = null,
    /** False for a working paper, which needs no letter. */
    val submission: Boolean = true,
    val templates: List<TemplateRef> = emptyList(),
) {
    /**
     * Why this may not go to a client yet. Every page of a dossier with blockers is marked as a draft. A line without
     * a product or without a datasheet is not among them: saying so openly is what the gap report is for.
     */
    fun blockers(): List<Blocker> {
        fun on(code: String, which: (DossierLine) -> Boolean) = lines.filter(which).takeIf { it.isNotEmpty() }?.let { Blocker(code, it.map(DossierLine::lineNo)) }
        return listOfNotNull(
            Blocker("details_missing").takeIf { project.name.isNullOrBlank() || project.bidder.isNullOrBlank() },
            Blocker("no_lines").takeIf { lines.isEmpty() },
            on("requirement_in_review") { it.needsReview },
            on("undecided") { !it.decided },
            on("product_withdrawn") { it.product?.withdrawn == true },
            when {
                !submission -> null
                letter == null -> Blocker("letter_missing")
                !letter.approved -> Blocker("letter_unapproved")
                !letter.current -> Blocker("letter_outdated")
                else -> null
            },
            on("value_untraced") { line -> line.results.any { it.untraced } },
        )
    }

    fun toJson(): String = mapper.writeValueAsString(this)
    fun hash(): String = MessageDigest.getInstance("SHA-256").digest(toJson().toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        internal val mapper: ObjectMapper = ObjectMapper().registerModules(kotlinModule(), JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)

        fun parse(json: String): Dossier = mapper.readValue(json)
    }
}

/** Which printing of a dossier this is. Kept apart from it: preparing the same content tomorrow is not new content. */
data class Issue(val revision: Int, val date: LocalDate, val draft: Boolean, val inputHash: String)

/** What `document_revision.snapshot` holds. */
data class Snapshot(val dossier: Dossier, val issue: Issue) {
    fun toJson(): String = Dossier.mapper.writeValueAsString(this)
    companion object { fun parse(json: String): Snapshot = Dossier.mapper.readValue(json) }
}
