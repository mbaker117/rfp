package com.rfp.service.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DocumentCurrencyTest {
    private fun of(text: String, stated: String?, part: String = text) = DocumentCurrency(text).of(stated, part)

    @Test
    fun `a currency the document never names is not believed`() {
        val text = "Ordering code L.P. (`)\n1SDA066799R1 8,530\nTotal MRP ₹ 250"
        assertThat(of(text, "JOD")).isEqualTo("INR")
        assertThat(of(text, null)).isEqualTo("INR")
    }

    @Test
    fun `signs and words are found beside figures and in lines about prices`() {
        assertThat(of("12.50 €", null)).isEqualTo("EUR")
        assertThat(of("Price in USD", null)).isEqualTo("USD")
        assertThat(of("5 $ each", null)).isEqualTo("USD")
        assertThat(of("JD 12.500", null)).isEqualTo("JOD")
        assertThat(of("السعر بالدينار: 12 دينار", null)).isEqualTo("JOD")
        assertThat(of("Rs. 1,14,830", "Rs")).isEqualTo("INR")
    }

    @Test
    fun `letters inside a part number are no currency`() {
        assertThat(DocumentCurrency("56JD16 6EGP2 40TL72 SR201 52JD91 price on request 56JD09").named).isEmpty()
    }

    @Test
    fun `with no currency in the document the model is heard, and dinars are the last resort`() {
        assertThat(of("K21R 1310", "eur")).isEqualTo("EUR")
        assertThat(of("K21R 1310", null)).isEqualTo("JOD")
    }

    @Test
    fun `with several, a price has the one stated for it or the one of its page, and else none`() {
        val text = "Price USD 100 or price JD 71.000"
        assertThat(of(text, "USD")).isEqualTo("USD")
        assertThat(of(text, "JD")).isEqualTo("JOD")
        assertThat(of(text, null, part = "Price USD 100")).isEqualTo("USD")
        assertThat(of(text, null)).isNull()
        assertThat(of(text, "GBP")).isNull()
    }
}
