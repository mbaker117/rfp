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
}
