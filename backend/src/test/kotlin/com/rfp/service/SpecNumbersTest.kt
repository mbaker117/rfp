package com.rfp.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SpecNumbersTest {

    @Test
    fun `plain numbers and numeric strings`() {
        assertThat(SpecNumbers.parse(12.375)).isEqualTo(12.375)
        assertThat(SpecNumbers.parse(3)).isEqualTo(3.0)
        assertThat(SpecNumbers.parse("1.15")).isEqualTo(1.15)
        assertThat(SpecNumbers.parse(" 40 ")).isEqualTo(40.0)
    }

    @Test
    fun `mixed fractions as printed in catalogs`() {
        assertThat(SpecNumbers.parse("13 3/8")).isEqualTo(13.375)
        assertThat(SpecNumbers.parse("12 3⁄8")).isEqualTo(12.375)   // fraction slash, as extracted from the PDF
        assertThat(SpecNumbers.parse("5/8")).isEqualTo(0.625)
        assertThat(SpecNumbers.parse("1-7/8")).isEqualTo(1.875)
    }

    @Test
    fun `values that are not a single number stay unparsed`() {
        assertThat(SpecNumbers.parse("115/230")).isNull()          // dual voltage, not a fraction to evaluate
        assertThat(SpecNumbers.parse("56H")).isNull()
        assertThat(SpecNumbers.parse("14.0/6.9-7.0")).isNull()
        assertThat(SpecNumbers.parse("1/0")).isNull()
        assertThat(SpecNumbers.parse("")).isNull()
        assertThat(SpecNumbers.parse(null)).isNull()
        assertThat(SpecNumbers.parse(true)).isNull()
    }

    @Test
    fun `a row of zeros is a size, not the number zero`() {
        assertThat(SpecNumbers.parse("0")).isEqualTo(0.0)
        assertThat(SpecNumbers.parse("0.5")).isEqualTo(0.5)
        assertThat(listOf("00", "000", "0000").map { SpecNumbers.parse(it) }).containsOnlyNulls()
    }

    @Test
    fun `two ratings are not a fraction`() {
        assertThat(listOf("50/60", "60/50", "12/24", "10/20", "24/48").map { SpecNumbers.parse(it) }).containsOnlyNulls()
        assertThat(SpecNumbers.parse("3 2/10")).isEqualTo(3.2)      // how fuse ratings are printed
        assertThat(SpecNumbers.parse("5 43/64")).isEqualTo(5.671875)
        assertThat(SpecNumbers.parse("1/12")).isEqualTo(1.0 / 12)
    }
}
