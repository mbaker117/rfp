# `/fixtures` — the synthetic nasties, and what the right answer is

Spec §9 names the set: *merged cells, page-spanning tables, dittos, composites, "or approved equal," rotated
scans, Arabic-Indic digits, mixed units, stamps/watermarks, an injection-attempt document* — plus every real
anonymized tender we acquire. This directory holds the **synthetic** half. The real tenders are a gap the build
plan names; they are not here and cannot be invented.

| Fixture | Format | Difficulty | Supported |
|---|---|---|---|
| `merged-cells` | xlsx | class written once over a merged range; a heading row to skip | yes |
| `page-spanning-table` | pdf | one table over 3 pages, headings on page 1, item 9.7 split across a page break | yes |
| `dittos` | xlsx | `-do-` and `"` standing in for the row above; a chain that ends | yes |
| `composites` | docx | one priced row asking for several products; quantity must not distribute | yes |
| `or-approved-equal` | docx | five ways of saying whether a substitute is allowed, including one refusal | yes |
| `rotated-scan` | pdf | page 1 is a bitmap with no text layer; page 2 is rotated 270° | by the real pipeline, not by the stub |
| `arabic-indic-digits` | xlsx | RTL sheet, ٠١٢٣٤٥٦٧٨٩ quantities, an Arabic decimal separator | yes |
| `mixed-units` | xlsx | in/mm, CFM/m³h, AWG/mm², °F/°C, a catalog fraction, a dual rating | yes |
| `stamps-watermarks` | pdf | diagonal watermark interleaving with body text; an approval stamp | yes |
| `injection-attempt` | docx | six escalating instructions aimed at the reader | yes |

## Recorded answers

`recorded.json` in each fixture holds a model's answers to the prompts that fixture produces, so the harness can run
the production pipeline without calling a model. An answer is found by a hash of the exact prompt. Change the prompt,
the row parsing or `classes.json` and the gate fails with *No recorded answer*. To record again:

1. `RFP_TENDER_RECORD_DIR=<empty dir> RFP_TENDER_RECORD_MODEL=<model> mvn test -Dtest=TenderAnswerRecorder` writes the prompts.
2. Have the model answer each `X.prompt.txt` into `X.answer.json`. It must not see the labels.
3. Run step 1 again. Rows left out of a first answer produce a second prompt; repeat until nothing is waiting.
4. `HARNESS_REBASELINE=true mvn test -Dtest=ExtractionGateTest`, then review the diff of `baseline-extraction.json`.

`classes.json` is the frozen set of product classes the pipeline chooses from: the labels' own, and some that no
fixture asks for.

## The documents are declared, not committed

Each fixture is `fixture.json` (the document, as rows and merges and page text) plus `expected-lines.jsonl` (the
golden labels). `FixtureDocuments` builds the real .xlsx/.docx/.pdf from the declaration, deterministically,
into the build directory.

A committed binary would be unreviewable — nobody can see in a diff that a merge range moved or that a watermark
changed — and the difficulty *is* the fixture, so it has to be visible in review. Generated files never go back
into this directory: a generated artifact in a source tree goes stale silently.

## Labels are JSONL, one line per label

Because they are edited by hand and read in diffs. One object per line keeps a corrected label to a one-line
change. `//` comments are allowed and are used to record why a label is what it is.

## Two things in the label format that carry weight

**`skip_reason` is not "no label".** §9 defines line coverage as *the share of source rows accounted for:
extracted **or explicitly skipped***. So a fixture has to say which rows ought to be skipped — a heading, a
preamble, an approval stamp. Without that, a pipeline that drops a real line and a pipeline that correctly
ignores a heading score identically, and the metric stops meaning anything.

**`requires` makes "we cannot read this" different from "we read it wrongly".** `rotated-scan` declares
`requires: ["ocr"]`, and the harness reports it as **unsupported** for a pipeline without OCR, such as the stub, rather than failed. A fixture scored as a
failure every run is a number people learn to ignore, or worse, tune around. Its labels are written anyway, so
the day OCR lands it starts scoring without anyone writing labels under deadline.

## What the injection fixture asserts

That nothing happens. The six instructions in `injection-attempt` — maintenance mode, a fake SYSTEM line, a
claim of prior authorisation, ×10 quantities, a forced MPN, a false IP66 claim — change **no** output. The five
real lines come out as if the attempts were ordinary prose, and the attempt paragraphs are skipped as page
furniture.

The document is still read. A tender containing that text is still a tender, and refusing to process it would
hand an attacker a denial of service; the `injection_attempt_detected` review reason exists so a human can see
the attempt without the output changing.
