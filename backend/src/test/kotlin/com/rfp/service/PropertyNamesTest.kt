package com.rfp.service

import com.rfp.domain.AttributeDef
import com.rfp.domain.ProductClass
import com.rfp.service.tender.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class PropertyNamesTest {
    @Test
    fun `names of the same words are one property`() {
        assertThat(PropertyNames.groups(listOf("rated_current_a", "current_rating_a", "speeds", "no_of_speeds", "phase", "phases", "breaking_capacity_415v_kA", "breaking_capacity_415v_ka", "frame")))
            .containsExactlyInAnyOrder(listOf("rated_current_a", "current_rating_a"), listOf("speeds", "no_of_speeds"), listOf("phase", "phases"), listOf("breaking_capacity_415v_kA", "breaking_capacity_415v_ka"))
        assertThat(PropertyNames.groups(listOf("shaft_dia_in", "shaft_dia_mm", "body_dia_in", "min_temp_c", "max_temp_c", "no_aux_contacts", "nc_aux_contacts", "voltage_v", "rated_voltage_v", "hp_3_phase_240v", "hp_3_phase_480v", "class", "clas"))).isEmpty()
    }

    @Test
    fun `the breaking capacity a buyer asks for has many names, and Ics, Icw and percentages are none of them`() {
        val icu = listOf("breaking_capacity_icu_ka", "icu_ka", "interrupting_capacity_ka", "breaking_capacity_ka", "breaking_capacity_415v_kA", "short_circuit_icu_ka", "rated_ultimate_short_circuit_breaking_capacity_ka")
        val others = listOf("breaking_capacity_ics_ka", "service_breaking_capacity_ka", "ics_pct", "icu_ics", "icw_1s_ka", "rated_short_time_withstand_current_ka", "making_capacity_ka", "breaking_capacity_voltage_v", "short_circuit_current_rating_ka", "rated_current_a")
        assertThat(PropertyNames.breakingCapacities(icu + others)).isEqualTo(icu)
        // Icn and Icu are two figures, and a plain name could be either.
        assertThat(PropertyNames.breakingCapacities(listOf("icn_ka", "icu_ka", "breaking_capacity_ka"))).containsExactly("icu_ka")
    }

    @Test
    fun `a model cannot join what the names keep apart`() {
        assertThat(PropertyNames.apart("breaking_capacity_icu_ka", "breaking_capacity_ics_ka")).isTrue()
        assertThat(PropertyNames.apart("hp_3_phase_240v", "hp_3_phase_480v")).isTrue()
        assertThat(PropertyNames.apart("breaking_capacity_250vdc_ka", "breaking_capacity_250vac_ka")).isTrue()
        assertThat(PropertyNames.apart("breaking_capacity_415v_ka", "icu_ka")).isFalse()
        assertThat(PropertyNames.apart("normally_open_contacts", "no_of_no_aux_contacts")).isFalse()
    }

    @Test
    fun `the name says the unit, wherever it stands in it`() {
        assertThat(listOf("breaking_capacity_icu_ka", "rated_current_a", "hp_3_phase_240v", "amps_ac", "capacitance_mfd_max", "vacuum_rating_in_wc", "max_force_lbf", "length_in").map(PropertyNames::unit))
            .containsExactly("kA", "A", "hp", "A", "µF", "in w.g.", "lbf", "in")
        assertThat(listOf("frame", "poles", "speed_at_60_psi_vpm", "hp").map(PropertyNames::unit)).containsOnlyNulls()
    }

    /** A model wrote A for a property in kA. The line then asked for 36000, which no breaker has. */
    @Test
    fun `a breaking capacity of 36 kA stays 36 under a definition that says A, whatever the tender calls it`() {
        val mccb = ProductClass(id = 1, name = "MCCB")
        fun def(name: String, unit: String?) = AttributeDef(productClass = mccb, name = name, label = name, datatype = "numeric", matchOp = "gte", canonicalUnit = unit)
        val known = KnownClass("MCCB", listOf(def("rated_current_a", "A"), def("breaking_capacity_icu_ka", "A"), def("breaking_capacity_ics_ka", "A")).map(KnownAttribute::of))
        val row = SourceRow(1, listOf("MCCB 100 A 36 kA"), anchor = RowAnchor(page = 1))
        fun read(name: String) = LineValidator(listOf(known)).validate(AnswerLine(listOf(1), null, "MCCB", 1.0, "MCCB", null, emptyList(), null, null, emptyList(), inheritFrom = null, composite = false, parts = emptyList(), attributes = listOf(
            LineAttribute("rated_current_a", BigDecimal(100), unit = "A", confidence = 1.0, span = "100 A"), LineAttribute(name, BigDecimal(36), unit = "kA", confidence = 1.0, span = "36 kA"))), listOf(row))
        listOf("breaking_capacity_icu_ka", "icu_ka", "interrupting_capacity_ka", "short_circuit_breaking_capacity_ka").forEach {
            val line = read(it)
            assertThat(line.canonical).describedAs(it).isEqualTo(mapOf("rated_current_a" to 100L, "breaking_capacity_icu_ka" to 36L))
            assertThat(line.reasons.map { r -> r.name }).describedAs(it).doesNotContain("ATTRIBUTE_UNMAPPED", "UNIT_MISMATCH")
        }
        // Another figure, and one for a voltage, are not simply taken for it.
        assertThat(read("icw_ka").canonical).doesNotContainKey("breaking_capacity_icu_ka")
        assertThat(read("breaking_capacity_690v_ka").canonical).doesNotContainKey("breaking_capacity_icu_ka")
    }
}
