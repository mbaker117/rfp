package com.rfp.service.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MakeTest {
    @Test
    fun `the code a type begins with is its series, and a make is left alone`() {
        assertThat(Make.corrected(mapOf("brand" to "K21R", "poles" to 4), "K21R 132 S4-2", "Motor")).isEqualTo(mapOf("series" to "K21R", "poles" to 4))
        assertThat(Make.corrected(mapOf("brand" to "W41R", "series" to "W41R"), null, "w41r 90 L4")).isEqualTo(mapOf("series" to "W41R"))
        listOf(Triple("QA1", "19RT80", "Rod end"), Triple("3M", "3M 8210", "Mask"), Triple("Dayton", "Dayton 5K", "Motor"), Triple("K21R", "K21RX 9", "Motor"), Triple("K21R", "K21R", "Motor"))
            .forEach { (brand, mpn, name) ->
                assertThat(Make.corrected(mapOf("brand" to brand), mpn, name)).describedAs("$brand of $mpn").isEqualTo(mapOf("brand" to brand))
            }
    }
}
