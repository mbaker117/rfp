package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.Product
import com.rfp.repository.ProductRepository

/**
 * Which product of a supplier a catalog entry is: supplier item number, then part number (only a row with no
 * conflicting item number), and by name only when the entry has neither. Catalog names are generic
 * ("Capacitor-Start AC Motor 1/2 HP 56C"), so a name match for an identified product would merge different items.
 */
internal class ProductFinder(private val productRepo: ProductRepository) {
    private val mapper = ObjectMapper()

    fun find(supplierId: Long, itemNumber: String?, partNumber: String?, name: String): Product? {
        val itemNo = itemNumber?.trim()?.takeIf { it.isNotEmpty() }
        val mpn = partNumber?.trim()?.takeIf { it.isNotEmpty() }
        itemNo?.let { productRepo.findAllBySupplierIdAndItemNo(supplierId, it).firstOrNull()?.let { found -> return found } }
        if (mpn != null) {
            return productRepo.findAllBySupplierIdAndMpnIgnoreCase(supplierId, mpn)
                .firstOrNull { row -> itemNo == null || storedItemNo(row).let { it == null || it.equals(itemNo, ignoreCase = true) } }
        }
        if (itemNo != null) return null
        return productRepo.findAllBySupplierIdAndNameIgnoreCase(supplierId, name).firstOrNull()
    }

    private fun storedItemNo(product: Product): String? =
        runCatching { mapper.readTree(product.attributes).path("item_no").asText(null) }.getOrNull()?.takeIf { it.isNotBlank() }

    companion object {
        /** The same order, as one word: two entries of one catalog with the same key are the same product. */
        fun key(itemNo: Any?, mpn: String?, name: String): String {
            fun clean(v: Any?) = v?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            return clean(itemNo)?.let { "item:$it" } ?: clean(mpn)?.let { "mpn:$it" } ?: "name:${clean(name)}"
        }
    }
}
