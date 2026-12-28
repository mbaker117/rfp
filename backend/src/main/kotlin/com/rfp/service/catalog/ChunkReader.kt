package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import com.rfp.service.CatalogBatchResult
import com.rfp.service.CatalogChunker

/**
 * Has a model read one chunk of a catalog and does not take its word for having read all of it.
 *
 * Where the chunk prints order codes ([PrintedCodes]), every further question names the codes that are missing, and only
 * products with one of those are taken from the answer. A model asked for "the rest" repeats what it has already said, and
 * a repeated list can slip by a row: right codes with their neighbours' currents. Where there are no such codes, it is
 * asked to go on after the products it has given.
 */
internal class ChunkReader(
    private val fatal: (Throwable) -> Boolean,
    /** The text, the products to leave out, and the order codes to read; one of the two lists is empty. */
    private val ask: (text: String, already: List<String>, only: List<String>) -> CatalogBatchResult,
) {
    /** [cutOff]: something is certainly missing. */
    data class Read(val products: List<ParsedProduct>, val calls: Int, val cutOff: Boolean)

    /**
     * @param start what an earlier import read of this chunk; only what is missing from it is asked for
     * @param elsewhere what other chunks have been read as: an index at the end of a catalog prints every code again
     */
    fun read(chunk: CatalogChunker.Chunk, start: List<ParsedProduct>?, elsewhere: ReadCodes): Read {
        val products = Collected(chunk.text)
        var calls = 0
        var truncated = false
        if (start != null) products.addAll(start) else {
            val first = ask(chunk.text, emptyList(), emptyList())
            calls++
            products.addAll(first.products)
            truncated = first.truncated
        }
        return if (coded(chunk, products.all)) missing(chunk, products, calls, truncated, elsewhere)
        else rest(chunk, products, calls, truncated)
    }

    /** Whether the products of this chunk go by codes that can be recognised in it. */
    private fun coded(chunk: CatalogChunker.Chunk, products: List<ParsedProduct>): Boolean {
        val codes = PrintedCodes.of(chunk.text, ReadCodes().with(products).shapes)
        return codes.size >= Unread.FEW && products.count { p -> numbers(p).any { it in codes } } * 5 >= products.size * 4
    }

    private fun missing(chunk: CatalogChunker.Chunk, products: Collected, before: Int, truncated: Boolean, elsewhere: ReadCodes): Read {
        var calls = before
        var idle = 0
        // A whole chunk that was answered with nothing is asked about page by page.
        var whole = products.all.isNotEmpty()
        val settled = mutableSetOf<String>()
        while (true) {
            val read = elsewhere.withMentions(products.all)
            val open = chunk.parts.map { (page, text) -> Unread.of(page, text, read) }.filter { truncated || it.isLoss }
                .map { it.copy(missing = it.missing - settled) }.filter { it.missing.isNotEmpty() }
            if (open.isEmpty()) return Read(products.all, calls, cutOff = false)
            if (calls >= MAX_CODED_CALLS || idle >= MAX_IDLE) return Read(products.all, calls, cutOff = truncated)
            val wanted = (if (whole) open.flatMap { it.missing.entries } else open.first().missing.entries).take(CODES_PER_CALL).associate { it.key to it.value }
            val answer = try {
                ask(if (whole) chunk.text else open.first().text, emptyList(), wanted.values.toList())
            } catch (e: Exception) {
                // What was read before stays. The first call, and errors every call would meet, still fail the chunk.
                if (calls == 0 || fatal(e)) throw e
                return Read(products.all, calls + 1, cutOff = true)
            }
            calls++
            val found = answer.products.filter { p -> numbers(p).any { it in wanted } }
            products.addAll(found)
            if (found.isEmpty()) {
                idle++
                if (!whole) settled += wanted.keys
                whole = false
            } else {
                idle = 0
                // The answer was finished, so what it leaves out is no product to this model.
                if (!answer.truncated) settled += wanted.keys
            }
        }
    }

    private fun rest(chunk: CatalogChunker.Chunk, products: Collected, before: Int, cut: Boolean): Read {
        var calls = before
        var truncated = cut
        var added = products.all.size
        while (truncated && added > 0 && calls < MAX_CALLS) {
            val answer = try {
                ask(chunk.text, products.identities, emptyList())
            } catch (e: Exception) {
                if (fatal(e)) throw e
                return Read(products.all, calls + 1, cutOff = true)
            }
            calls++
            added = products.addAll(answer.products, repeated = true)
            truncated = answer.truncated
        }
        return Read(products.all, calls, cutOff = truncated)
    }

    /** The products so far, each once. A maker prints one type designation beside several ratings, and each of them is a product. */
    private class Collected(private val text: String) {
        private val seen = linkedMapOf<String, MutableList<Stated>>()
        val all = mutableListOf<ParsedProduct>()
        val identities: List<String> get() = seen.keys.toList()

        /** @param repeated this may be an earlier answer once more, so a designation gets no more ratings than the page prints it */
        fun addAll(products: List<ParsedProduct>, repeated: Boolean = false): Int = products.count { p ->
            val entry = Stated.of(p)
            val same = seen.getOrPut(identity(p)) { mutableListOf() }
            val room = !repeated || same.isEmpty() || PrintedCodes.timesPrinted(identity(p), text).let { it == 0 || same.size < it }
            (room && same.all { entry.distance(it) > 0 }).also { if (it) { same += entry; all += p } }
        }
    }

    companion object {
        private const val MAX_CALLS = 8
        private const val MAX_CODED_CALLS = 14
        private const val MAX_IDLE = 2
        /** A model names a hundred codes back reliably and their products fit into one answer. */
        private const val CODES_PER_CALL = 100

        /** The supplier's item number is the most specific identifier in a catalog, then the part number. */
        fun identity(p: ParsedProduct): String =
            (p.attributes["item_no"]?.toString()?.takeIf { it.isNotBlank() } ?: p.mpn?.takeIf { it.isNotBlank() } ?: p.name).trim()

        private fun numbers(p: ParsedProduct): List<String> = listOfNotNull(p.attributes["item_no"]?.toString(), p.mpn).map(PrintedCodes::normal)
    }
}

/**
 * One order code that was read with two different figures although the page prints it once. One of them belongs to a
 * neighbour and nothing tells which, so the product is kept without that figure: it is then never offered as a sure match,
 * and a person is asked.
 */
internal data class Disputed(val product: ParsedProduct, val values: Map<String, Pair<Any, Any>>, val price: Boolean) {
    companion object {
        /** [products] with every code only as often as [text] prints it, and what had to be left out for that. */
        fun settle(products: List<ParsedProduct>, text: String): Pair<List<ParsedProduct>, List<Disputed>> {
            val groups = products.groupBy { ChunkReader.identity(it) }
            if (groups.size == products.size) return products to emptyList()
            val disputed = mutableListOf<Disputed>()
            val kept = groups.values.flatMap { same ->
                val first = same.first()
                val printed = if (same.size == 1) 0 else PrintedCodes.timesPrinted(ChunkReader.identity(first), text)
                // An order number of the supplier's own is one product however often it is printed.
                if (printed == 0 || same.size <= printed) return@flatMap if (Stated.of(first).ordered) listOf(first) else same
                val values = linkedMapOf<String, Pair<Any, Any>>()
                same.drop(1).forEach { other -> Stated.of(first).disputes(Stated.of(other)).forEach { values.putIfAbsent(it, first.attributes.getValue(it) to other.attributes.getValue(it)) } }
                val prices = same.mapNotNull { it.price }.distinctBy { it.stripTrailingZeros() }
                // What only one of them states is no contradiction.
                val all = same.drop(1).fold(first.attributes) { sum, p -> p.attributes + sum }
                val one = first.copy(attributes = all - values.keys, price = prices.singleOrNull(), currency = same.firstOrNull { it.price != null }?.currency)
                if (values.isNotEmpty() || prices.size > 1) disputed += Disputed(one, values, prices.size > 1)
                listOf(one)
            }
            return kept to disputed
        }
    }
}
