package com.rfp.service.matching

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class RulePredicateTest {
    private val facts = mapOf("text" to "قاطع 4P, door-mounted", "brand" to "Schneider Electric", "rating" to "63-100", "weight" to 2.5, "name" to "NSX  Breaker")
    private fun test(json: String) = Condition.parse(ObjectMapper().readTree(json)).test { IndexValue.of(it, facts[it]) }
    private fun leaf(field: String, op: String, value: String) = """{"field":"$field","op":"$op","value":$value}"""

    @Test
    fun `values are compared as the matcher reads them`() {
        assertThat(test(leaf("text", "contains", "\"DOOR mounted\""))).isTrue()
        assertThat(test(leaf("text", "contains", "\"door mount\""))).isFalse()
        assertThat(test(leaf("text", "contains", "\"قاطع ٤p\""))).isTrue()
        assertThat(test(leaf("brand", "eq", "\"schneider\""))).isTrue()
        assertThat(test(leaf("name", "eq", "\"nsx breaker\""))).isTrue()
        assertThat(test(leaf("weight", "eq", "\"2.50\""))).isTrue()
        assertThat(test(leaf("rating", "gte", "100"))).describedAs("adjustable up to 100").isTrue()
        assertThat(test(leaf("rating", "lte", "50"))).isFalse()
    }

    @Test
    fun `not knowing is neither yes nor no, however it is combined`() {
        val unknown = leaf("origin", "eq", "\"EU\"")
        val yes = leaf("weight", "gte", "1")
        val no = leaf("weight", "gte", "9")
        assertThat(test(unknown)).isNull()
        assertThat(test("""{"not":$unknown}""")).isNull()
        assertThat(test("""{"all":[$yes,$unknown]}""")).isNull()
        assertThat(test("""{"all":[$no,$unknown]}""")).isFalse()
        assertThat(test("""{"any":[$no,$unknown]}""")).isNull()
        assertThat(test("""{"any":[$yes,$unknown]}""")).isTrue()
    }

    @Test
    fun `a rule that says something unusable is refused with the reason`() {
        fun refused(json: String, type: String = "exclude", scope: String = "global") = assertThatThrownBy { RulePredicate.parse(json, type, scope) }.isInstanceOf(IllegalArgumentException::class.java)
        refused("nonsense").hasMessageContaining("not valid JSON")
        refused("""{"products":{}}""").hasMessageContaining("Unknown part")
        refused("{}").hasMessageContaining("which products")
        refused("""{"product":{"field":"brand","op":"like","value":"x"}}""").hasMessageContaining("not an operator")
        refused("""{"product":{"field":"brand","op":"eq"}}""").hasMessageContaining("this one has: field, op")
        refused("""{"product":{"field":"a; drop","op":"eq","value":"x"}}""").hasMessageContaining("not a valid field")
        refused("""{"product":{"field":"rating","op":"gte","value":"big"}}""").hasMessageContaining("needs a number")
        refused("""{"product":{"field":"name","op":"contains","value":"-"}}""").hasMessageContaining("a word to look for")
        refused("""{"product":{"all":[]}}""").hasMessageContaining("1 to 50")
        refused("""{"product":${"""{"not":""".repeat(6)}{"field":"a","op":"eq","value":1}${"}".repeat(6)}}""").hasMessageContaining("too deeply")
        refused("{}", "accessory_bundle").hasMessageContaining("needs the accessory")
        refused("""{"accessory":{"mpn":"x"}}""", "exclude").hasMessageContaining("Only an accessory rule")
        assertThat(RulePredicate.parse("{}", "exclude", "principal").product).isNull()
    }
}
