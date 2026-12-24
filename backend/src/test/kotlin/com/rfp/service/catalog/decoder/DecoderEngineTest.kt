package com.rfp.service.catalog.decoder

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * T2 decoding (spec §4.1, §4.2 A3, Appendix B).
 *
 * A decoder that half-understands a part number is worse than no decoder: its output carries provenance
 * `decoder` and confidence 1.0, which outranks every parse that might have corrected it. So most of these tests
 * are about refusing to decode.
 */
class DecoderEngineTest {

    private val loader = DecoderPackLoader()
    private val schneider = loader.load().single { it.pack.principal == "Schneider Electric" }
    private val engine = DecoderEngine(loader.load())

    // ------------------------------------------------- the pack and its suite

    @Test
    fun `the shipped pack passes its own suite, which is what licenses it to run`() {
        val failures = DecoderSuite.run(schneider)

        assertThat(failures).describedAs("§4.2 A3: a pack that fails its suite cannot deploy").isEmpty()
    }

    @Test
    fun `the pack ships at least the thirty cases the spec demands`() {
        assertThat(schneider.cases).hasSizeGreaterThanOrEqualTo(DecoderSuite.MINIMUM_CASES)
    }

    @Test
    fun `the engine loaded the pack and rejected none`() {
        assertThat(engine.loadedPackIds).contains("Schneider Electric/ComPacT NSX@1.0")
        assertThat(engine.rejectedPackIds).isEmpty()
    }

    // ------------------------------------------------- Appendix B, token by token

    @Test
    fun `the spec's worked example decodes exactly as Appendix B says`() {
        val result = engine.decode("C25B3TM250", "Schneider Electric")

        assertThat(result.clean).isTrue()
        assertThat(result.attributes["frame_size_a"]?.num).isEqualByComparingTo(BigDecimal("250"))
        assertThat(result.attributes["breaking_capacity_ka"]?.num).isEqualByComparingTo(BigDecimal("25"))
        assertThat(result.attributes["poles"]?.num).isEqualByComparingTo(BigDecimal("3"))
        assertThat(result.attributes["trip_unit_type"]?.text).isEqualTo("thermal-magnetic")
        assertThat(result.attributes["rated_current_a"]?.num).isEqualByComparingTo(BigDecimal("250"))
        assertThat(result.attributes["device_type"]?.text).isEqualTo("MCCB")
    }

    @Test
    fun `an absent optional token yields no attribute rather than a default`() {
        val result = engine.decode("C25B3MA", "Schneider Electric")

        assertThat(result.clean).isTrue()
        // A default here would be an invented fact stamped `decoder`, outranking any parse that knew better.
        assertThat(result.attributes).doesNotContainKey("rated_current_a")
        assertThat(result.attributes["trip_unit_type"]?.text).isEqualTo("magnetic only")
    }

    // ---------------------------------------------------------- refusing to guess

    @Test
    fun `a token outside its lookup table is not passed through`() {
        // 'X' is not a breaking-capacity letter. Carrying it through as text would put "X kA" in the catalog.
        val result = engine.decode("C25X3TM250", "Schneider Electric")

        assertThat(result.clean).isFalse()
    }

    @Test
    fun `another manufacturer's part is not decoded with this grammar`() {
        val result = engine.decode("5SL6116-7", "Schneider Electric")

        assertThat(result.decoded).isFalse()
        assertThat(result.unmatched).isEqualTo("5SL6116-7")
    }

    @Test
    fun `the pattern is anchored, so a longer code cannot partially match`() {
        assertThat(engine.decode("C25B3TM250X", "Schneider Electric").decoded).isFalse()
        assertThat(engine.decode("XC25B3TM250", "Schneider Electric").decoded).isFalse()
    }

    @Test
    fun `naming the wrong principal does not borrow another principal's grammar`() {
        val result = engine.decode("C25B3TM250", "Siemens")

        assertThat(result.decoded).isFalse()
    }

    @Test
    fun `an unknown MPN with no principal given still fails rather than guessing`() {
        assertThat(engine.decode("TOTALLY-MADE-UP").decoded).isFalse()
    }

    // --------------------------------------------------------- consistency rules

    @Test
    fun `a rated current above the frame size is reported as a violation`() {
        // C10 is a 100 A frame; TM630 would be a 630 A trip unit in it, which does not exist. The grammar
        // accepts the shape, so the cross-field rule is what catches it (§4.2 A6).
        val result = DecoderEngine.apply(schneider.pack, "C10B3TM630")

        assertThat(result.decoded).isTrue()
        assertThat(result.violations).isNotEmpty()
        assertThat(result.violations.first()).contains("cannot exceed its frame size")
        assertThat(result.clean).describedAs("a violation means the record must go to review").isFalse()
    }

    @Test
    fun `a derated breaker is not a violation`() {
        val result = DecoderEngine.apply(schneider.pack, "C25B3TM160")

        assertThat(result.violations).isEmpty()
        assertThat(result.clean).isTrue()
    }

    // ------------------------------------------- the suite is a real gate, not a label

    @Test
    fun `a pack whose cases are too few cannot run`() {
        val thin = LoadedPack(schneider.pack, schneider.cases.take(5))

        val engine = DecoderEngine(listOf(thin))

        assertThat(engine.loadedPackIds).isEmpty()
        assertThat(engine.rejectedPackIds).containsExactly(schneider.pack.id)
        assertThat(DecoderSuite.run(thin)).anySatisfy { assertThat(it).contains("at least 30") }
    }

    @Test
    fun `a pack whose cases never exercise a table entry cannot run`() {
        // The count alone is gameable: thirty variations on one frame size would pass it and prove nothing.
        val lopsided = LoadedPack(
            schneider.pack,
            List(35) { DecoderCase(mpn = "C25B3TM250", expect = mapOf("frame_size_a" to "250 A")) },
        )

        val failures = DecoderSuite.run(lopsided)

        assertThat(failures).anySatisfy { assertThat(it).contains("no test case exercises") }
        assertThat(DecoderEngine(listOf(lopsided)).loadedPackIds).isEmpty()
    }

    @Test
    fun `a pack whose expectations are wrong cannot run`() {
        val wrong = LoadedPack(
            schneider.pack,
            schneider.cases.map {
                if (it.mpn == "C25B3TM250") it.copy(expect = mapOf("breaking_capacity_ka" to "999 kA")) else it
            },
        )

        assertThat(DecoderSuite.run(wrong)).anySatisfy { assertThat(it).contains("expected '999 kA'") }
        assertThat(DecoderEngine(listOf(wrong)).loadedPackIds).isEmpty()
    }

    @Test
    fun `a pack whose own example breaks its own consistency rule cannot run`() {
        val contradictory = LoadedPack(
            schneider.pack,
            schneider.cases + DecoderCase(mpn = "C10B3TM630", expect = mapOf("frame_size_a" to "100 A")),
        )

        assertThat(DecoderSuite.run(contradictory))
            .anySatisfy { assertThat(it).contains("violates a consistency rule") }
    }

    @Test
    fun `a negative case that starts decoding cleanly fails the suite`() {
        // Widening the pattern alone is not enough to break a negative case: the lookup table still refuses the
        // unknown token, which is the defence in depth doing its job. It takes the careless change that widens
        // the grammar *and* the table together — and then the negative cases are what notice.
        val widened = schneider.pack.copy(
            mpnPattern = "^C(10|16|25|40|63)([BFNHSLX])([234])(TM|MA|ME|MIC)([0-9]{2,4})?$",
            tokens = schneider.pack.tokens.map {
                if (it.attribute == "breaking_capacity_ka") it.copy(lookup = it.lookup + ("X" to "999")) else it
            },
        )

        val failures = DecoderSuite.run(LoadedPack(widened, schneider.cases))

        assertThat(failures).anySatisfy { assertThat(it).contains("should be rejected by the grammar") }
    }

    @Test
    fun `an engine with no packs decodes nothing and says so`() {
        val empty = DecoderEngine()

        assertThat(empty.loadedPackIds).isEmpty()
        assertThat(empty.decode("C25B3TM250").decoded).isFalse()
    }
}
