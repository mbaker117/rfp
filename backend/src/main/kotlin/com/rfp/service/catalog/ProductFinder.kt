package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.Product
import com.rfp.dto.ParsedProduct
import com.rfp.repository.ProductRepository
import com.rfp.service.SpecNumbers
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.math.max

/** What a catalog says about one product, as far as it tells which product that is. */
internal data class Stated(val itemNo: String?, val mpn: String?, val name: String, val specs: Map<String, Any?>, val price: BigDecimal? = null, val currency: String? = null) {
    /**
     * The supplier gave it an order number of its own, and an order number is given once. A type designation is not: makers
     * print one beside several ratings, and a model often copies it into the item number as well.
     */
    val ordered: Boolean get() = clean(itemNo) != null && clean(itemNo) != clean(mpn)

    /** Two entries of one catalog with the same key are the same product, unless they [differ][differsFrom]. */
    val key: String get() = clean(itemNo)?.let { "item:$it" } ?: clean(mpn)?.let { "mpn:$it" } ?: "name:${clean(name)}"

    /** Under the same [key]: another figure for the same property, or another price. Words do not count, because one table says "steel" and the next "carbon steel". */
    fun differsFrom(other: Stated): Boolean = !ordered && distance(other) > 0

    fun distance(other: Stated): Int = FIGURE * figures(other) + if (price != null && other.price != null && currency == other.currency && price.compareTo(other.price) != 0) 1 else 0

    /** The number of properties that both state in figures, and not the same ones. */
    fun figures(other: Stated): Int = disputes(other).size

    /** Those properties. */
    fun disputes(other: Stated): Set<String> = specs.filter { (name, value) ->
        val mine = readings(value)
        val theirs = readings(other.specs[name])
        mine.isNotEmpty() && theirs.isNotEmpty() && mine.none { a -> theirs.any { b -> a.size == b.size && a.zip(b).all { (x, y) -> abs(x - y) <= 1e-6 * max(abs(x), abs(y)) } } }
    }.keys

    companion object {
        fun of(p: ParsedProduct, specs: Map<String, Any?> = p.attributes) = Stated(p.attributes["item_no"]?.toString(), p.mpn, p.name, specs, p.price, p.currency)

        private const val FIGURE = 10
        private val FIGURES = Regex("""[\d.,/\s×x–-]*\d[\d.,/\s×x–-]*""")
        private val NUMBER = Regex("""\d+(?:[.,]\d+)*""")
        private fun clean(v: String?) = v?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        /** The numbers of a value that is nothing but numbers ("4.2/5.3"), read both ways where a comma may be a decimal sign. */
        private fun readings(value: Any?): List<List<Double>> {
            if (value == null || value is Boolean) return emptyList()
            val text = value.toString().trim()
            if (SpecNumbers.isZerosCode(text)) return emptyList()
            SpecNumbers.parse(value)?.let { return listOf(listOf(it)) }
            if (!FIGURES.matches(text)) return emptyList()
            val parts = NUMBER.findAll(text).map { it.value }.toList()
            return listOf(parts.map { it.replace(",", "") }, parts.map { it.replace(".", "").replace(',', '.') })
                .map { reading -> reading.mapNotNull { it.toDoubleOrNull() } }.filter { it.size == parts.size }.distinct()
        }
    }
}

/**
 * Which product of a supplier a catalog entry is: supplier item number, then part number (only a row with no
 * conflicting item number), and by name only when the entry has neither. Catalog names are generic
 * ("Capacitor-Start AC Motor 1/2 HP 56C"), so a name match for an identified product would merge different items.
 *
 * Several products can share a part number or a name, see [Stated.differsFrom].
 */
internal class ProductFinder(private val productRepo: ProductRepository, private val priceOf: (Long) -> Pair<BigDecimal, String>? = { null }) {
    private val mapper = ObjectMapper()

    /**
     * @param said what the document being read has already said about a product; such a product is only found for an entry
     *   that repeats it, so that the next rating of a type becomes a product of its own
     * @param changed also finds a product whose figures or price differ: a later catalog may correct them
     */
    fun find(supplierId: Long, entry: Stated, said: Map<Long, Stated> = emptyMap(), changed: Boolean = true): Product? {
        val rows = rows(supplierId, entry)
        rows.firstOrNull { !entry.differsFrom(said[it.id] ?: stated(it, entry)) }?.let { return it }
        return if (changed) rows.filter { it.id !in said }.minByOrNull { entry.distance(stated(it, entry)) } else null
    }

    private fun rows(supplierId: Long, entry: Stated): List<Product> {
        val itemNo = entry.itemNo?.trim()?.takeIf { it.isNotEmpty() }
        val mpn = entry.mpn?.trim()?.takeIf { it.isNotEmpty() }
        val numbered = itemNo?.let { productRepo.findAllBySupplierIdAndItemNo(supplierId, it) }.orEmpty()
        if (mpn != null) return (numbered + productRepo.findAllBySupplierIdAndMpnIgnoreCase(supplierId, mpn)
            .filter { row -> itemNo == null || storedItemNo(row).let { it == null || it.equals(itemNo, ignoreCase = true) } }).distinctBy { it.id }
        if (itemNo != null) return numbered
        return productRepo.findAllBySupplierIdAndNameIgnoreCase(supplierId, entry.name)
    }

    private fun stated(row: Product, entry: Stated): Stated {
        val price = if (entry.price != null) priceOf(row.id) else null
        return Stated(storedItemNo(row), row.mpn, row.name, specs(row), price?.first, price?.second)
    }

    private fun specs(row: Product): Map<String, Any?> = runCatching { mapper.readValue(row.attributes, Map::class.java).entries.associate { it.key.toString() to it.value } }.getOrDefault(emptyMap())

    private fun storedItemNo(product: Product): String? = specs(product)["item_no"]?.toString()?.takeIf { it.isNotBlank() }
}
