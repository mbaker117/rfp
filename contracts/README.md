# `/contracts` — the JSON Schemas the pipeline is held to

Spec §13A: *"full JSON Schema files live in `/contracts`"*. These are those files. They are draft 2020-12.

| File | What it describes | Produced by | Consumed by |
|---|---|---|---|
| `tender-line.schema.json` | One extracted requirement line | Tender extraction (E3) | Validator → matching |
| `product.schema.json` | One catalog SKU as the matcher sees it | Catalog ingest (T0–T5) | Matching, proposal |
| `compliance-verdict.schema.json` | The verdict for one (line, product) pair | The deterministic engine (M4) | Review UI, documents |

## Why these are schemas and not just documentation

§8.2 makes validation a pipeline stage, not a lint: *JSON-schema validation on every response → **one** repair
attempt (validator error included) → deterministic fallback + flag. Never loop.* A response that fails is not
retried until it passes; it is repaired once, and then the line is flagged for review. That only works if the
schema is strict enough to catch a bad answer, which is why every object sets `additionalProperties: false` — a
model that invents a field has not understood the task, and silently dropping the field hides that.

## The three rules these files enforce that prose cannot

**1. An extracted value without a source span is an inference.** `source_span` is required on every attribute
and on `qty` in the Line Contract. §0 rule 4 makes every value traceable; a reviewer who cannot see where a
number came from cannot check it, and the harness cannot score it.

**2. Price is not part of a Product.** `product.schema.json` has no price field, and will not get one. Rule 9
keeps price out of every structure a prompt can reach; prices live in `product_price`, which the prompt-builder
has no import path to. A document carrying a price is not a Product, and the schema says so by rejecting the
field outright.

**3. "We cannot tell" is not "it does not comply."** In `compliance-verdict.schema.json`, an attribute with
`offered: null` **must** have verdict `UNVERIFIABLE`, and an `UNVERIFIABLE` result **must** state a `cause`.
Both are conditional subschemas, not conventions. A product that is silent about IP54 has not failed IP54, and
telling a client otherwise is the kind of error that loses the client.

Provenance is in `Product` for the same reason: field-level precedence
(`human > feed > decoder > cert_registry > llm_parse > scrape`) decides which write wins, and a lower-precedence
write must never overwrite a higher one. Without provenance on the value, that rule has nothing to read.

## Relationship to the code today

These schemas describe the **target** shape from the spec, which the current `tender_line` and `product` tables
do not yet reach — there are no source anchors, no per-attribute confidence, and no provenance column. That gap
is P1.1 and P2 in `docs/specta-build-plan.md`. The schemas are written first on purpose: P0's exit criterion is
a harness running end-to-end, and a harness scores output against a contract, so the contract has to exist
before the thing it measures.

`ContractSchemaTest` keeps them honest: it parses each schema, validates the spec's own Appendix A examples
against it, and asserts the three rules above still bite.
