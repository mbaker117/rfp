# `/decoders` — part-number rule packs (tier T2)

Spec §4.1 tier **T2**: *"attributes decoded from the MPN itself"*, provenance `decoder`, *"low cost once
written"*. §4.2 A3 adds the rule that matters most: *"Each pack ships with a test suite of ≥30 known
MPN→attribute cases; a pack that fails its suite cannot deploy."*

| Pack | Principal | Family | Cases |
|---|---|---|---|
| `schneider-compact-nsx` | Schneider Electric | ComPacT NSX | 39 |

## Why a decoder is worth writing

The MPN of an industrial product is not an opaque key — it is an encoding of the product. `C25B3TM250` states
frame 250 A, Icu 25 kA, 3 poles, thermal-magnetic trip unit at 250 A. A rule pack reads all of that with no
model, no PDF and no network call, which is why §4.1 ranks T2 above every parse: it is deterministic, so its
values carry `confidence = 1.0`.

That authority is also the danger. A decoder that half-understands a part number produces attributes that *look*
authoritative — provenance `decoder` outranks every parse that might have corrected them — and are wrong. So the
engine is deliberately unforgiving:

- **The pattern is anchored.** `C25B3TM250X` does not partially match. A longer code is a different product.
- **A token outside its lookup table is a decode failure, not a passthrough.** Carrying `X` through would put
  "X kA" in the catalog.
- **An absent optional token yields no attribute, never a default.** A default would be an invented fact stamped
  `decoder`.
- **The principal narrows the search.** Two manufacturers use overlapping code shapes, and decoding a Siemens
  part with a Schneider grammar gives confident nonsense. `5SL6116-7` is in the suite as a negative case for
  exactly that.
- **Cross-field rules run** (§4.2 A6). A 100 A frame cannot carry a 630 A trip unit; the grammar accepts the
  shape, so the consistency rule is what catches it, and a violation sends the record to review.

## The suite is a gate, not a label

`DecoderEngine` refuses to load a pack whose suite fails, and `DecoderSuite` lives in `main` rather than `test`
for that reason: the rule has to hold wherever an engine is constructed, not only where a deployment script runs.
A rejected pack is logged as an error and costs its own principal's decoding — not every principal's.

**The count alone is gameable**, so it is not the only check. Thirty variations on one frame size would satisfy
"≥30" and prove nothing, so the suite also requires that **every value every lookup table can produce appears in
at least one case**. The Schneider pack's 39 cases cover all five frame sizes, all six breaking-capacity letters,
all three pole counts, all four trip-unit types, the optional-token-absent case, and seven negative cases.

## Pack format

`pack.json` is the token grammar: one anchored regex over the whole MPN, one rule per capture group, optional
constant attributes and consistency rules. `cases.jsonl` is one case per line — `mpn` plus the `expect` map, or
`should_not_match` for a negative case, with a `note` where the reason is not obvious.

Declarative rather than code, like the harness fixtures, so a grammar can be reviewed by someone who knows
breakers rather than Kotlin. Unknown keys are fatal: a mistyped key that silently defaulted would make a pack
claim something its author did not write, and this is the tier whose claims outrank every parse.
