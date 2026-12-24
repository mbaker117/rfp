package com.rfp.service.catalog.decoder

/**
 * Runs a pack against its own cases (spec §4.2 A3: *"Ship with ≥30 known MPN→expected-attributes test cases; a
 * pack that fails its suite cannot deploy."*).
 *
 * This lives in main rather than test because the rule is a runtime one: [DecoderEngine] refuses to load a pack
 * whose suite fails, so the suite has to be runnable wherever the engine is built. A deployment-time check in a
 * script would be bypassed by anyone constructing an engine in code.
 */
object DecoderSuite {

    /** The spec's floor. Below this a pack is not considered tested at all. */
    const val MINIMUM_CASES = 30

    /** Every reason this pack may not run. Empty means it may. */
    fun run(loaded: LoadedPack): List<String> = buildList {
        val (pack, cases) = loaded

        if (cases.size < MINIMUM_CASES) {
            add("only ${cases.size} test cases; §4.2 A3 requires at least $MINIMUM_CASES")
        }

        // 30 variations on one frame size would satisfy the count and prove nothing, so every value a lookup
        // table can produce must appear in at least one case. This is the check that makes the number mean
        // something.
        addAll(uncoveredLookupEntries(pack, cases))

        cases.forEach { case ->
            val result = DecoderEngine.apply(pack, case.mpn)

            if (case.shouldNotMatch) {
                if (result.decoded && result.unmatched == null) {
                    add("'${case.mpn}' should be rejected by the grammar but decoded cleanly")
                }
                return@forEach
            }

            if (!result.decoded) {
                add("'${case.mpn}' did not decode (${result.unmatched})")
                return@forEach
            }
            if (result.unmatched != null) {
                add("'${case.mpn}' decoded with unresolved tokens: ${result.unmatched}")
            }
            // A pack whose own examples break its own consistency rules has one of the two wrong, and which one
            // is a question for whoever wrote it — but it must not run either way.
            result.violations.forEach { add("'${case.mpn}' violates a consistency rule: $it") }

            case.expect.forEach { (attribute, expected) ->
                val actual = result.attributes[attribute]?.display()
                if (actual == null) {
                    add("'${case.mpn}' produced no $attribute (expected '$expected')")
                } else if (!actual.equals(expected, ignoreCase = true)) {
                    add("'${case.mpn}' $attribute is '$actual', expected '$expected'")
                }
            }
        }
    }

    private fun uncoveredLookupEntries(pack: DecoderPack, cases: List<DecoderCase>): List<String> {
        val decoded = cases.filterNot { it.shouldNotMatch }
            .map { DecoderEngine.apply(pack, it.mpn) }
            .filter { it.decoded }

        return pack.tokens.filter { it.lookup.isNotEmpty() }.flatMap { rule ->
            val produced = decoded.mapNotNull { it.attributes[rule.attribute]?.display() }.toSet()
            rule.lookup.values.distinct()
                .filterNot { expected -> produced.any { it.equals(expected, ignoreCase = true) || it.startsWith("$expected ") } }
                .map { "no test case exercises ${rule.attribute} = '$it'" }
        }
    }
}
