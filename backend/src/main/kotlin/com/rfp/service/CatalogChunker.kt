package com.rfp.service

/**
 * Splits extracted catalog text into chunks small enough for one LLM extraction call each.
 * Pages (form-feed separated, see [DocumentParsingService]) are kept whole and packed together;
 * a page larger than [maxChars] is split on line boundaries, and a single over-long line is hard split.
 */
object CatalogChunker {
    private const val PAGE_BREAK = '\u000C'

    /** A chunk and the pages (1-based) its text came from, which is where its products' anchors have to point. */
    data class Chunk(val text: String, val pages: IntRange)

    fun chunk(text: String, maxChars: Int): List<String> = chunkWithPages(text, maxChars).map { it.text }

    fun chunkWithPages(text: String, maxChars: Int): List<Chunk> {
        require(maxChars > 0) { "maxChars must be positive" }
        val units = text.split(PAGE_BREAK)
            .mapIndexed { index, page -> index + 1 to page.trim() }
            .filter { (_, page) -> page.isNotEmpty() }
            .flatMap { (number, page) ->
                (if (page.length <= maxChars) listOf(page) else splitLines(page, maxChars)).map { number to it }
            }

        val chunks = mutableListOf<Chunk>()
        val current = StringBuilder()
        var firstPage = 0
        var lastPage = 0
        for ((page, unit) in units) {
            if (current.isNotEmpty() && current.length + 1 + unit.length > maxChars) {
                chunks.add(Chunk(current.toString(), firstPage..lastPage))
                current.clear()
            }
            if (current.isEmpty()) firstPage = page else current.append('\n')
            current.append(unit)
            lastPage = page
        }
        if (current.isNotEmpty()) chunks.add(Chunk(current.toString(), firstPage..lastPage))
        return chunks
    }

    private fun splitLines(page: String, maxChars: Int): List<String> =
        page.lines()
            .filter { it.isNotBlank() }
            .flatMap { line -> if (line.length <= maxChars) listOf(line) else line.chunked(maxChars) }
}
