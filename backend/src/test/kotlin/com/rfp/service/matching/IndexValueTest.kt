package com.rfp.service.matching

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class IndexValueTest {
    private fun num(name: String, value: Any) = IndexValue.of(name, value)?.num
    private fun same(name: String, a: String, b: String) = IndexValue.of(name, a)!!.key == IndexValue.of(name, b)!!.key

    @Test
    fun `a number is read from a text only with the unit the property is measured in`() {
        assertThat(num("coil_voltage_v", "24VAC")).isEqualTo(24.0)
        assertThat(num("maximum_voltage", "600 V a.c.")).isEqualTo(600.0)
        assertThat(num("voltage_v", "0.4 kV")).isEqualTo(400.0)
        assertThat(num("power_hp", "7 1/2 hp")).isEqualTo(7.5)
        assertThat(num("amps_a", "160 mA")).isEqualTo(0.16)
        assertThat(num("temp_c", "-40 °C")).isEqualTo(-40.0)
        assertThat(num("output_phase", "ثلاثي")).isEqualTo(3.0)

        assertThat(num("amps_a", "160 m")).describedAs("metres").isNull()
        assertThat(num("coil_voltage_v", "24V AC; 24V DC")).isNull()
        assertThat(num("coil_voltage_v", "115 to 120V")).isNull()
        assertThat(num("voltage_v", "600V AC/300V DC")).isNull()
        assertThat(num("voltage_v", "115/230 V")).isNull()
        assertThat(num("mounting", "24 V")).describedAs("not a voltage").isNull()
        assertThat(num("shank_thread_size", "M6x1.0")).isNull()
        assertThat(num("nema_size", "Size 00")).isNull()
    }

    @Test
    fun `a third of a horsepower is one size however many decimals the catalog prints`() {
        val third = num("power_hp", "1/3")
        listOf(0.33, "0.333", 0.3333, 0.3333333333333333, "0.333 hp").forEach { assertThat(num("power_hp", it)).describedAs("$it").isEqualTo(third) }
        listOf(0.166, 0.167, 0.1667, 0.17).forEach { assertThat(num("input_hp", it)).describedAs("$it").isEqualTo(num("input_hp", "1/6")) }
        listOf(0.3, 0.34, 0.35, 0.125, 0.25, 0.5, 1.33).forEach { assertThat(num("power_hp", it)).isEqualTo((it as Number).toDouble()) }
        assertThat(num("capacitance_mfd", 0.33)).describedAs("not a fraction there").isEqualTo(0.33)
    }

    @Test
    fun `a small fuse is sized in hundredths of an ampere, and two currents are not a fraction`() {
        fun amps(text: String, name: String = "amps_a") = IndexValue.of(name, text)!!.num
        assertThat(listOf("15/100", "15/100 A", "1/200").map { amps(it) }).containsExactly(0.15, 0.15, 0.005)
        assertThat(listOf("30/100", "60/30", "30/60", "100/200").map { amps(it) }).containsOnlyNulls()
        assertThat(amps("15/100", "voltage_v")).isNull()
    }

    @Test
    fun `spelling is ignored only where it cannot carry a meaning`() {
        assertThat(same("starter_type", "Nonreversing", "non-reversing")).isTrue()
        assertThat(same("enclosure", "NEMA 4X", "nema4x")).isTrue()
        assertThat(same("aux", "1 NO", "1NO")).isTrue()
        assertThat(same("voltage_v", "115/230", "230/115 V")).isTrue()

        assertThat(same("size", "1-1/2", "11/2")).isFalse()
        assertThat(same("thread", "M6x1.0", "M6x10")).isFalse()
        assertThat(same("rotation", "CW/CCW", "CW CCW")).isFalse()
        assertThat(same("gauge", "1/0", "10")).isFalse()
        assertThat(same("range", "A-H", "AH")).isFalse()
        assertThat(same("voltage_v", "115/230V AC", "115/230V DC")).isFalse()
        assertThat(same("starter_type", "Reversing", "Nonreversing")).isFalse()
    }

    @Test
    fun `several voltages are read with their kind, or not at all`() {
        fun read(text: String) = VoltageRatings.of("voltage_v", text)?.let { it.ac to it.dc }
        assertThat(read("600V AC/300V DC")).isEqualTo(listOf(600.0) to listOf(300.0))
        assertThat(read("600V AC/DC")).isEqualTo(listOf(600.0) to listOf(600.0))
        assertThat(read("24 V DC; 110/120 V AC; 220/240 V AC")).isEqualTo(listOf(110.0, 120.0, 220.0, 240.0) to listOf(24.0))
        assertThat(read("24, 120 V AC")).isEqualTo(listOf(24.0, 120.0) to emptyList<Double>())
        assertThat(read("115/230 V")).isEqualTo(listOf(115.0, 230.0) to listOf(115.0, 230.0))
        listOf("110 to 240V AC/DC", "208-230/460", "1,200/2,400 V", "24V AC with adapter").forEach { assertThat(read(it)).describedAs(it).isNull() }
        assertThat(VoltageRatings.of("bore_dia_in", "115/230")).isNull()
    }
}
