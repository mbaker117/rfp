package com.rfp.service.tender

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/** The parts of `tender.extraction_report` meant for the tender's owner. Cost and call counts are for operators. */
object ExtractionReportView {
    private val mapper = ObjectMapper()

    fun of(report: String?): JsonNode? =
        (report?.let(mapper::readTree) as? ObjectNode)?.deepCopy()?.retain("issues", "skipped", "error")
}
