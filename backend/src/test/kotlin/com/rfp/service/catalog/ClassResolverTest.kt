package com.rfp.service.catalog

import com.rfp.service.catalog.ClassResolver.ClassCandidate
import com.rfp.service.catalog.ClassResolver.Method
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Stage A5 (§4.2, §8.1). The doctrine violation being repaired is that the extraction prompt asks a model to
 * *name* the class, which §8.1 forbids outright — that is how a catalog acquires "AC Motor", "Motor, AC" and
 * "A.C. Motors" as three classes that cannot be matched against each other.
 *
 * The structural guarantee is §0 rule 3's, applied to classes: a model may only return an id from a list it was
 * given, and an id outside that list is **rejected in code**.
 */
class ClassResolverTest {

    private val mccb = ClassCandidate(1, "MCCB", listOf("poles", "rated_current_a", "breaking_capacity_ka"))
    private val luminaire = ClassCandidate(2, "Luminaire", listOf("power_w", "colour_temperature_k"))
    private val cable = ClassCandidate(3, "Power Cable", listOf("cores", "cross_section_mm2"))
    private val classes = listOf(mccb, luminaire, cable)

    @Test
    fun `an alias wins outright, because it is deterministic`() {
        val resolver = ClassResolver(aliases = mapOf("moulded case circuit breaker" to 1L), classes = classes)

        val resolution = resolver.resolve("Moulded Case Circuit Breaker")

        assertThat(resolution.classId).isEqualTo(1L)
        assertThat(resolution.method).isEqualTo(Method.ALIAS)
        assertThat(resolution.confidence).isEqualTo(1.0f)
    }

    @Test
    fun `a clear lexical winner needs no model call`() {
        var asked = false
        val resolver = ClassResolver(classes = classes, selector = { _, _, _ -> asked = true; null })

        val resolution = resolver.resolve("Luminaire, LED panel 600x600")

        assertThat(resolution.classId).isEqualTo(2L)
        assertThat(resolution.method).isEqualTo(Method.LEXICAL)
        assertThat(asked).describedAs("a clear winner is not worth paying a model for").isFalse()
    }

    @Test
    fun `an ambiguous record goes to the model, restricted to the shortlist`() {
        var offered: List<ClassCandidate>? = null
        val resolver = ClassResolver(classes = classes, selector = { _, _, candidates ->
            offered = candidates
            candidates.first { it.name == "MCCB" }.id
        })

        val resolution = resolver.resolve("4 pole 63 A device", listOf("poles", "rated_current_a"))

        assertThat(resolution.classId).isEqualTo(1L)
        assertThat(resolution.method).isEqualTo(Method.SELECTED)
        assertThat(offered).isNotNull
        assertThat(offered!!.size).describedAs("§4.2 A5 says at most ten candidates").isLessThanOrEqualTo(10)
    }

    @Test
    fun `a model that returns an id outside the shortlist gets nothing`() {
        // Rule 3 applied to classes. A model cannot widen the class set however it is prompted.
        val resolver = ClassResolver(classes = classes, selector = { _, _, _ -> 9999L })

        val resolution = resolver.resolve("4 pole 63 A device")

        assertThat(resolution.classId).isNull()
        assertThat(resolution.method).isEqualTo(Method.UNRESOLVED)
    }

    @Test
    fun `abstention is a correct answer, not an error`() {
        val resolver = ClassResolver(classes = classes, selector = { _, _, _ -> null })

        val resolution = resolver.resolve("something nobody can classify")

        // §4.2 A7 would rather review a record than publish it under a class nobody was sure of.
        assertThat(resolution.classId).isNull()
        assertThat(resolution.method).isEqualTo(Method.UNRESOLVED)
        assertThat(resolution.considered).describedAs("the shortlist is kept, for the reviewer").isNotEmpty()
    }

    @Test
    fun `with no classes at all nothing is invented`() {
        val resolver = ClassResolver(classes = emptyList(), selector = { _, _, _ -> 1L })

        assertThat(resolver.resolve("MCCB 4 pole").classId).isNull()
    }

    @Test
    fun `without a selector the deterministic rungs still work`() {
        // An offline import and a unit test both want this: alias and lexical, no model.
        val resolver = ClassResolver(aliases = mapOf("mccb" to 1L), classes = classes)

        assertThat(resolver.resolve("MCCB").classId).isEqualTo(1L)
        assertThat(resolver.resolve("4 pole 63 A device").method).isEqualTo(Method.UNRESOLVED)
    }

    @Test
    fun `shared attribute names break a tie between near-synonyms`() {
        val motorAc = ClassCandidate(10, "Motor", listOf("power_kw", "poles", "frame_size"))
        val pump = ClassCandidate(11, "Pump", listOf("flow_m3h", "head_m"))
        val resolver = ClassResolver(classes = listOf(motorAc, pump), selector = { _, _, candidates ->
            candidates.first().id
        })

        val resolution = resolver.resolve("three phase unit", listOf("power_kw", "poles", "frame_size"))

        assertThat(resolution.considered).containsExactly(10L, 11L)
    }

    @Test
    fun `the resolver records what it considered, so a bad assignment can be explained`() {
        val resolver = ClassResolver(classes = classes, selector = { _, _, _ -> 1L })

        val resolution = resolver.resolve("ambiguous thing")

        assertThat(resolution.considered).isNotEmpty()
    }
}
