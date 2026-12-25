package com.rfp.service.matching

import com.rfp.domain.TenderLine
import com.rfp.repository.ProductPriceRepository
import com.rfp.repository.ProductRepository
import com.rfp.repository.TenderSupplierRepository
import com.rfp.service.MatchingEngineService
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import java.math.BigDecimal

data class SearchResultDto(
    val productId: Long,
    val name: String,
    val mpn: String?,
    val score: Int,
    val lineVerdict: Answer?,
    /** Requirements it fails or does not state. */
    val notConfirmed: List<String>,
    /** A rule says not to offer this product on this line. */
    val ruledOut: Boolean,
    val price: BigDecimal?,
    val currency: String,
    val supplierName: String,
)

/** A person looking for another product for a line: what the tender's suppliers offer, each with the matcher's own verdict. */
@Service
open class ProductFinder(
    private val productRepo: ProductRepository,
    private val productPriceRepo: ProductPriceRepository,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val matching: MatchingEngineService,
) {
    open fun search(line: TenderLine, q: String): List<SearchResultDto> {
        if (q.isBlank()) return emptyList()
        val supplierIds = tenderSupplierRepo.findSupplierIdsByTenderId(line.tender.id)
        val found = productRepo.searchByNameOrMpn(q.trim(), PageRequest.of(0, 50)).content.filter { it.supplier.id in supplierIds && it.offered }
        val verdicts = matching.check(line, found.map { it.id })
        val ruledOut = matching.ruledOut(line, found.map { it.id })
        return found.map { p ->
            val price = productPriceRepo.findById(p.id).orElse(null)
            val verdict = verdicts[p.id]
            SearchResultDto(
                productId = p.id, name = p.name, mpn = p.mpn, score = verdict?.score ?: 0, lineVerdict = verdict?.lineVerdict,
                notConfirmed = verdict?.results.orEmpty().filter { !it.informational && it.verdict != Answer.COMPLIANT }.map { it.attr },
                ruledOut = p.id in ruledOut, price = price?.price, currency = price?.currency ?: "JOD", supplierName = p.supplier.name,
            )
        }.sortedWith(compareBy<SearchResultDto> { it.ruledOut }.thenByDescending { it.score }).take(10)
    }
}
