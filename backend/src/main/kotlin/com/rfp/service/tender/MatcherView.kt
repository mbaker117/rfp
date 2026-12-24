package com.rfp.service.tender

import com.rfp.domain.ProductClass
import com.rfp.service.AttributeSchemaService

/** What the matcher compares products with: `tender_line.attributes`. */
object MatcherView {
    fun of(canonical: Map<String, Any>, brands: List<LineBrand>, productClass: ProductClass?, schema: AttributeSchemaService?): Map<String, Any> {
        // A make the tender insists on is a requirement like any other. One it allows a substitute for is not, and
        // comparing it would mark every substitute as a deviation.
        val mandatoryBrand = brands.singleOrNull()?.takeIf { it.equalAllowed == false }?.let { mapOf("brand" to it.brand) } ?: emptyMap()
        val required = canonical + mandatoryBrand
        // Duplicate spec names were merged per class: use the canonical names products are stored under.
        return productClass?.let { schema?.canonicalize(it.id, required) } ?: required
    }
}
