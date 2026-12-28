package com.rfp.service.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DecimalCommaTest {
    @Test
    fun `a document is asked as a whole`() {
        val european = (1..12).joinToString("\n") { "$it,5 IE3 - W41R 80 G$it 1.310,00" }
        assertThat(DecimalComma.usedIn(european)).isTrue()
        assertThat(DecimalComma.usedIn(european + "\nEN 60034-1.1")).isTrue()
        assertThat(DecimalComma.usedIn((1..200).joinToString("\n") { "Model $it 1/2 HP 1,725 RPM $1,310.00 0.5 A" })).isFalse()
        assertThat(DecimalComma.usedIn("0,37 and 1,1")).describedAs("too little to tell").isFalse()
        assertThat(DecimalComma.usedIn((1..200).joinToString("\n") { "Pages 12,14,16 of 1,310" })).isFalse()
    }

    @Test
    fun `figures get a point, and words, numbers of parts and plain numbers stay`() {
        val stated = mapOf<String, Any>("a" to "0,37", "b" to "11,0/15,0", "c" to "1.310,5", "d" to "IP 55, IC 411", "item_no" to "12,5", "mpn" to "1,1", "e" to 1.5, "f" to "3.000", "g" to "6,3 – 10")
        assertThat(DecimalComma.plain(stated)).isEqualTo(stated + mapOf("a" to "0.37", "b" to "11.0/15.0", "c" to "1310.5", "g" to "6.3 – 10"))
    }
}
