package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class PrintedCodesTest {

    private fun product(itemNo: String, vararg specs: Pair<String, Any>) = ParsedProduct("Breaker", "Breaker", null, null, null, mapOf("item_no" to itemNo, *specs))

    @Test
    fun `order codes of any maker are found and figures, dates and units are not`() {
        assertThat(PrintedCodes.of("16 1SDA066799R1 n 8,530 | 19YW03 3RV2011-1JA10 6ES7214 1200RPM 1000VAC 2.5 1,14,830 IP54 28/12/2026 M12x1.5").values)
            .containsExactly("1SDA066799R1", "19YW03", "3RV2011-1JA10", "6ES7214")
    }

    @Test
    fun `a plain number is a code only where the catalog orders by such numbers`() {
        assertThat(PrintedCodes.of("403578 12500")).isEmpty()
        assertThat(PrintedCodes.of("403578 12500", ReadCodes().with(listOf(product("403577"))).shapes).values).containsExactly("403578")
    }

    @Test
    fun `an identifier is counted whatever spaces stand inside it, and not inside a longer one`() {
        assertThat(PrintedCodes.timesPrinted("K21R 132 S4", "K21R132S4 5.5\nK21R 132  S4 7.5\nK21R 132 S42")).isEqualTo(2)
    }

    @Test
    fun `many missing codes are a loss, a few are not`() {
        val page = (10..29).joinToString("\n") { "$it 1SDA0667${it}R1" }
        fun read(upTo: Int) = Unread.of(1, page, ReadCodes().with((10..upTo).map { product("1SDA0667${it}R1") }))

        assertThat(Unread.of(1, page, ReadCodes()).isLoss).isTrue()
        assertThat(read(24).isLoss).isTrue()
        assertThat(read(26).isLoss).isFalse()
        assertThat(read(26).missing.values).containsExactly("1SDA066727R1", "1SDA066728R1", "1SDA066729R1")
    }

    @Test
    fun `a maker's model, an accessory and a code printed without its last signs belong to rows that were read`() {
        val page = (10..19).joinToString("\n") { "Tritan 40BS${it}H 1 36GA$it" } + "\nneeds 2MDV4000 and 1SBL137001R"
        val read = ReadCodes().withMentions((10..19).map { product("36GA$it", "capacitor_item_no" to "2MDV4000") } + product("1SBL137001R1310"))

        assertThat(Unread.of(1, page, read).missing).isEmpty()
    }

    @Test
    fun `an item number that was not read is missing also beside one of another table that was`() {
        val page = (10..19).joinToString("\n") { "4L$it 36GA$it 5L$it 458T$it" }
        val read = ReadCodes().with((10..19).map { product("36GA$it") } + product("458T99"))

        assertThat(Unread.of(1, page, read).missing).hasSize(10)
    }

    @Test
    fun `a page of standards is no loss of this catalog's products`() {
        val page = "IEC60947 IEC60898 IEC61008 IEC61009 IEC60269 IEC60034"
        val read = ReadCodes().with(listOf(product("1SDA066799R1")))

        assertThat(Unread.of(1, page, read).isLoss).isTrue()
        assertThat(Unread.of(1, page, read).knownOnly(read).isLoss).isFalse()
    }
}
