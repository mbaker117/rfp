package com.rfp.service.catalog

import org.apache.pdfbox.text.PDFTextStripper

/**
 * Stage A2 of §4.2: *"Triage (deterministic, no LLM). For PDFs: per-page text-layer coverage, table-region
 * density, language ID, rotation detection. Output: per-page route (`t3_parse` | `t4_vision`) + document
 * profile."*
 *
 * Triage exists to stop money being spent in the wrong place. A page with a text layer costs almost nothing to
 * read and a vision call costs real money; sending every page to vision because some pages are scans is the
 * single easiest way to make catalog ingest uneconomic. Equally, sending a scanned page to a text parser
 * produces an empty result that looks like a page with no products on it.
 *
 * Deterministic, as the spec insists. Asking a model which pages are scanned would cost a call per page to
 * answer a question `getText().isBlank()` already answers.
 */
object DocumentTriage {

    enum class Route {
        /** Has a usable text layer: parse it as text (§4.1 T3). */
        T3_PARSE,
        /** No usable text: a vision model is the only way in (§4.1 T4), and it is expensive. */
        T4_VISION,
        /** Nothing on the page at all — a separator or a blank. Neither route; skip it and say so. */
        SKIP,
    }

    data class PageProfile(
        val page: Int,
        val characters: Int,
        /** Rotation in degrees as the page declares it. A scan fed sideways is often 90 or 270. */
        val rotation: Int,
        /**
         * Rows that look like table rows: two or more runs of text separated by a gap. Catalogs are tables, so
         * a page dense in them is a page worth parsing carefully.
         */
        val tableLikeRows: Int,
        val route: Route,
        /** Set when the page needs a human's attention regardless of route, e.g. it is rotated. */
        val note: String? = null,
    )

    data class Profile(
        val pages: List<PageProfile>,
        /** The dominant script, which decides digit handling and PDF font selection downstream. */
        val script: Script,
        val error: String? = null,
    ) {
        val pageCount: Int get() = pages.size
        val textPages: List<PageProfile> get() = pages.filter { it.route == Route.T3_PARSE }
        val visionPages: List<PageProfile> get() = pages.filter { it.route == Route.T4_VISION }

        /**
         * The share of pages a text parser can read. §12's first open question is what proportion of a catalog
         * needs the expensive tiers, and this is the measurement that answers it for a given file.
         */
        val textCoverage: Double
            get() = if (pages.isEmpty()) 0.0 else textPages.size.toDouble() / pages.count { it.route != Route.SKIP }
                .coerceAtLeast(1)
    }

    enum class Script { LATIN, ARABIC, MIXED, UNKNOWN }

    fun profile(bytes: ByteArray): Profile = try {
        org.apache.pdfbox.Loader.loadPDF(bytes).use { document ->
            val stripper = PDFTextStripper()
            val pages = (1..document.numberOfPages).map { pageNumber ->
                stripper.startPage = pageNumber
                stripper.endPage = pageNumber
                val text = runCatching { stripper.getText(document) }.getOrDefault("")
                val page = document.getPage(pageNumber - 1)
                profileOf(pageNumber, text, page.rotation, hasImage(page))
            }
            Profile(pages, scriptOf(pages, document, stripper))
        }
    } catch (e: Exception) {
        // A file that cannot be opened is a document-level fact, not a per-page one, and the caller needs the
        // reason rather than an empty profile that reads like an empty catalog.
        Profile(emptyList(), Script.UNKNOWN, error = "could not open as PDF: ${e.message}")
    }

    /** Those of [pages] that carry an image: with no text on them, they are pictures of a page. */
    fun pictures(bytes: ByteArray, pages: List<Int>): List<Int> = org.apache.pdfbox.Loader.loadPDF(bytes).use { document -> pages.filter { it <= document.numberOfPages && hasImage(document.getPage(it - 1)) } }

    private fun profileOf(page: Int, text: String, rotation: Int, hasImage: Boolean): PageProfile {
        val characters = text.count { !it.isWhitespace() }
        val tableRows = text.lineSequence().count { line -> TABLE_ROW.containsMatchIn(line) }

        val route = when {
            // Character count alone cannot tell a scan from a blank page — both have no text — and conflating
            // them is the exact mistake triage exists to prevent. The distinguishing signal is whether the page
            // carries an image: a scanned page is a picture of text, a blank page is nothing at all.
            characters == 0 -> if (hasImage) Route.T4_VISION else Route.SKIP
            // A handful of characters is a scan with a page number stamped on it, not a text page. Routing it to
            // T3 yields an empty parse that reads as a page holding no products.
            characters < MINIMUM_TEXT_CHARS && hasImage -> Route.T4_VISION
            characters < MINIMUM_TEXT_CHARS -> Route.SKIP
            else -> Route.T3_PARSE
        }

        val note = when {
            rotation % 360 != 0 -> "page is rotated $rotation°"
            route == Route.T4_VISION && characters == 0 -> "no text layer; an image-only page needs vision or OCR"
            route == Route.T4_VISION -> "only $characters characters of text beside an image; treated as a scan"
            route == Route.SKIP && characters > 0 -> "only $characters characters and no image; treated as furniture"
            else -> null
        }

        return PageProfile(page, characters, rotation, tableRows, route, note)
    }

    /**
     * Whether the page draws an image. Checked rather than inferred, because "no text" is true of a scanned
     * catalog page and of a blank separator alike, and they need opposite treatment.
     */
    private fun hasImage(page: org.apache.pdfbox.pdmodel.PDPage): Boolean = runCatching {
        val resources = page.resources ?: return false
        resources.xObjectNames.any { name ->
            runCatching { resources.isImageXObject(name) }.getOrDefault(false)
        }
    }.getOrDefault(false)

    private fun scriptOf(
        pages: List<PageProfile>,
        document: org.apache.pdfbox.pdmodel.PDDocument,
        stripper: PDFTextStripper,
    ): Script {
        if (pages.none { it.characters > 0 }) return Script.UNKNOWN
        stripper.startPage = 1
        stripper.endPage = minOf(document.numberOfPages, SCRIPT_SAMPLE_PAGES)
        val sample = runCatching { stripper.getText(document) }.getOrDefault("")
        val arabic = sample.count { it in '؀'..'ۿ' }
        val latin = sample.count { it in 'A'..'Z' || it in 'a'..'z' }
        return when {
            arabic == 0 && latin == 0 -> Script.UNKNOWN
            arabic > latin * 2 -> Script.ARABIC
            latin > arabic * 2 -> Script.LATIN
            else -> Script.MIXED
        }
    }

    /** Two or more runs of non-space text separated by two or more spaces — the shape of a laid-out table row. */
    private val TABLE_ROW = Regex("""\S+\s{2,}\S+\s{2,}\S+""")

    /**
     * Below this a page is treated as a scan. Chosen so a page carrying only a header and a page number does not
     * read as text; a real catalog page carries hundreds of characters.
     */
    private const val MINIMUM_TEXT_CHARS = 80
    private const val SCRIPT_SAMPLE_PAGES = 5
}
