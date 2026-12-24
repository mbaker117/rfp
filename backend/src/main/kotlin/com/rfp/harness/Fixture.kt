package com.rfp.harness
/**
 * One harness fixture: a document that is hard to read in a specific, named way, plus the labels that say what
 * the right answer is (spec §9).
 *
 * The document is **declared, not committed as a binary**. A committed .xlsx is unreviewable — nobody can see in
 * a diff that a merge range moved — whereas the rows and the merges written out in JSON are the fixture, and
 * [FixtureDocuments] turns them into a real file deterministically. The nastiness is the point, so it has to be
 * visible in review.
 */
data class Fixture(
    /** Directory name, and the fixture's id in every report. */
    val slug: String,
    /** The single difficulty this fixture exists to exercise, in the spec's own words (§9). */
    val nasty: String,
    /** What a reader needs to know to judge the golden labels — usually why the obvious answer is wrong. */
    val notes: String = "",
    /**
     * Capabilities the pipeline needs before this fixture can pass at all: `ocr` for a page with no text layer.
     * A fixture listing a capability we do not have is reported as **unsupported**, never as a failure — the
     * difference between "we cannot read this yet" and "we read it wrongly" is the difference between a roadmap
     * item and a bug, and a harness that conflates them teaches nothing.
     */
    val requires: List<String> = emptyList(),
    val document: FixtureDocument,
) {
    val format: String get() = document.kind
}
/**
 * A fixture document in declarative form. One of [sheets], [pages] or [paragraphs]/[tables] is used, according
 * to [kind].
 */
data class FixtureDocument(
    /** `xlsx`, `pdf` or `docx`. */
    val kind: String,
    val sheets: List<FixtureSheet> = emptyList(),
    val pages: List<FixturePage> = emptyList(),
    val paragraphs: List<String> = emptyList(),
    val tables: List<FixtureTable> = emptyList(),
)
data class FixtureSheet(
    val name: String,
    val rows: List<List<String?>>,
    /** Merge ranges in A1 notation, e.g. `A2:A4`. The cell value lives in the top-left; the rest read as blank. */
    val merges: List<String> = emptyList(),
    /** Right-to-left sheet, as an Arabic BOQ arrives. */
    val rtl: Boolean = false,
)
data class FixturePage(
    val lines: List<String> = emptyList(),
    /** Page rotation in degrees. A scan is often 90 or 270 out. */
    val rotation: Int = 0,
    /** Drawn diagonally across the page, in grey, under the text — a stamp or a watermark. */
    val watermark: String? = null,
    /**
     * True renders the text as a picture and leaves no text layer, which is what a scanned page actually is.
     * Such a fixture must also declare `requires: ["ocr"]`.
     */
    val imageOnly: Boolean = false,
)
data class FixtureTable(val rows: List<List<String>>)
/**
 * A golden label: what the pipeline should produce for one source row. Deliberately a subset of the full
 * TenderLine contract — the harness scores what a stub or an early pipeline can actually be held to, and
 * `/contracts/tender-line.schema.json` stays the full shape.
 */
data class GoldenLine(
    val lineNo: String,
    /** Normalised description. Compared loosely: the harness scores fields, not prose. */
    val description: String? = null,
    val qty: Double? = null,
    val qtyUnit: String? = null,
    /** Attribute name to expected value, already in canonical units where the spec has one. */
    val attributes: Map<String, Any?> = emptyMap(),
    /** The class the line asks for, by local name. */
    val className: String? = null,
    /** True when the line names a brand but permits an equivalent ("or approved equal"). */
    val equalAllowed: Boolean? = null,
    /** line_no of the row this one inherits unstated values from — a ditto, or a sub-item under a heading. */
    val inheritFrom: String? = null,
    /** True when one source row asks for several distinct items. */
    val composite: Boolean = false,
    /**
     * Set when the row is correctly *not* extracted: a heading, a blank, commercial terms. Line coverage counts
     * a skip as accounted for (§9), so a fixture has to state which rows ought to be skipped — otherwise a
     * pipeline that drops a real line and a pipeline that correctly ignores a heading score the same.
     */
    val skipReason: String? = null,
    /** For a skip: words that identify the row, so that a pipeline can be credited for skipping this row and no other. */
    val row: String? = null,
    /** True when the line must be flagged rather than answered confidently. */
    val requiresHumanReview: Boolean = false,
)
