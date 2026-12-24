package com.rfp.service.catalog

import com.rfp.service.catalog.ValueNormalizer.DecimalStyle
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Stage A4 (§4.2). Each of these failures corrupts a number silently rather than erroring, which is why they
 * need tests rather than care.
 */
class ValueNormalizerTest {

    // ------------------------------------------------------- Arabic-Indic digits

    @Test
    fun `Arabic-Indic digits are digits`() {
        assertThat(ValueNormalizer.latinDigits("٢٤")).isEqualTo("24")
        assertThat(ValueNormalizer.latinDigits("١٢٠")).isEqualTo("120")
        // Extended Arabic-Indic, as used in Persian and Urdu documents.
        assertThat(ValueNormalizer.latinDigits("۴۲")).isEqualTo("42")
    }

    @Test
    fun `the Arabic decimal separator is a decimal point, not a comma`() {
        // U+066B looks like a comma. Read as a thousands separator, ٢٫٥ becomes 25 — a tenfold error upward.
        assertThat(ValueNormalizer.number("٢٫٥")).isEqualByComparingTo("2.5")
    }

    @Test
    fun `the Arabic thousands separator is dropped`() {
        assertThat(ValueNormalizer.number("١٢٬٥٠٠")).isEqualByComparingTo("12500")
    }

    @Test
    fun `a cell mixing both digit sets is read, because Jordanian tenders mix them`() {
        assertThat(ValueNormalizer.latinDigits("٤ x 16 mm2")).isEqualTo("4 x 16 mm2")
        assertThat(ValueNormalizer.number("٢٤")).isEqualByComparingTo("24")
    }

    @Test
    fun `non-Latin digits are detectable, so a document can record that it uses them`() {
        assertThat(ValueNormalizer.hasNonLatinDigits("٢٤ عدد")).isTrue()
        assertThat(ValueNormalizer.hasNonLatinDigits("24 No.")).isFalse()
    }

    // ------------------------------------------------------------------ ranges

    @Test
    fun `a stated range yields both bounds`() {
        val range = ValueNormalizer.range("63-100 A adjustable")

        assertThat(range?.low).isEqualByComparingTo("63")
        assertThat(range?.high).isEqualByComparingTo("100")
        assertThat(range?.comparator).isEqualTo("range")
        assertThat(range?.unit).isEqualTo("A")
    }

    @Test
    fun `an en dash and the word to are both ranges`() {
        assertThat(ValueNormalizer.range("63–100 A")?.high).isEqualByComparingTo("100")
        assertThat(ValueNormalizer.range("40 to 180 F")?.high).isEqualByComparingTo("180")
        assertThat(ValueNormalizer.range("٤٠ إلى ١٨٠")?.high).isEqualByComparingTo("180")
    }

    @Test
    fun `at least and at most are different requirements from exactly`() {
        // "min. 25 kA" and "25 kA" ask for different things, and the matcher has to know which.
        assertThat(ValueNormalizer.range("min. 25 kA")?.comparator).isEqualTo("gte")
        assertThat(ValueNormalizer.range("not less than 25 kA")?.comparator).isEqualTo("gte")
        assertThat(ValueNormalizer.range("≥ 25 kA")?.comparator).isEqualTo("gte")
        assertThat(ValueNormalizer.range("max. 100 W")?.comparator).isEqualTo("lte")
        assertThat(ValueNormalizer.range("up to 100 W")?.comparator).isEqualTo("lte")
        assertThat(ValueNormalizer.range("25 kA")?.comparator).isEqualTo("eq")
    }

    @Test
    fun `a reversed range is not treated as a range`() {
        // "100-63" is a typo or a different reading; inventing a bound either way would be worse than refusing.
        val range = ValueNormalizer.range("100-63 A")

        assertThat(range?.high).isNull()
    }

    // ------------------------------------------------------- decimal ambiguity

    @Test
    fun `a locale profile resolves the comma, because a document is internally consistent`() {
        assertThat(ValueNormalizer.number("1,234", DecimalStyle.DOT)).isEqualByComparingTo("1234")
        assertThat(ValueNormalizer.number("1,234", DecimalStyle.COMMA)).isEqualByComparingTo("1.234")
    }

    @Test
    fun `both marks present is unambiguous whichever order they come in`() {
        assertThat(ValueNormalizer.number("1,234.56")).isEqualByComparingTo("1234.56")
        assertThat(ValueNormalizer.number("1.234,56")).isEqualByComparingTo("1234.56")
    }

    @Test
    fun `without a locale, three trailing digits read as grouping and fewer as a fraction`() {
        // The convention both styles share. Getting this wrong is a factor of a thousand, in the direction
        // nobody checks.
        assertThat(ValueNormalizer.number("1,234")).isEqualByComparingTo("1234")
        assertThat(ValueNormalizer.number("12,5")).isEqualByComparingTo("12.5")
        assertThat(ValueNormalizer.number("2.5")).isEqualByComparingTo("2.5")
    }

    @Test
    fun `a dual rating is not a number at all`() {
        // 115/230 V is two ratings. Resolving it to either invents a requirement the document never made.
        assertThat(ValueNormalizer.number("115/230")).isNull()
        assertThat(ValueNormalizer.number("230/400 V")).isNull()
    }

    @Test
    fun `nothing in, nothing out`() {
        assertThat(ValueNormalizer.number(null)).isNull()
        assertThat(ValueNormalizer.number("")).isNull()
        assertThat(ValueNormalizer.number("   ")).isNull()
        assertThat(ValueNormalizer.number("no price")).isNull()
        assertThat(ValueNormalizer.range("thermal-magnetic")).isNull()
    }

    @Test
    fun `a negative value survives`() {
        assertThat(ValueNormalizer.number("-40")).isEqualByComparingTo("-40")
        assertThat(ValueNormalizer.range("-40 to 85 C")?.low).isEqualByComparingTo("-40")
    }

    @Test
    fun `a unit is picked up from the text`() {
        assertThat(ValueNormalizer.range("36 kA")?.unit).isEqualTo("kA")
        assertThat(ValueNormalizer.range("2.5 mm2")?.unit).isEqualTo("mm2")
        assertThat(ValueNormalizer.range("600 CFM")?.unit).isEqualTo("CFM")
        assertThat(ValueNormalizer.range("24")?.unit).isNull()
    }
}
