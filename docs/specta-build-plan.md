# Specta Build Plan — toward Build Spec v1

Supersedes `specta-gap-analysis.md` (written 2026-07-25, describes the pre-V3 `instrument`/`company` era).
Status verified against the code on 2026-12-24. Phases and exit criteria are the spec's own (§10); this file
tracks where the code stands against each and what has to be built.

**The decision this plan follows:** build toward the spec, in spec phase order. The repo currently implements a
simpler, different system — supplier-scoped catalog upload/crawl → one-shot tender parse → in-memory
attribute-ratio scoring → three priced proposal variants — and the spec's load-bearing machinery is absent.

**The rule the spec sets and this plan keeps:** phases are gated by harness numbers, not by code being written.
No phase is "done" because its files exist.

---

## P0 — foundations (harness, router, telemetry)

Exit: the harness runs end-to-end on a stub pipeline. **Met** — see below.

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P0.1 | `llm_call` telemetry: tokens in/out, cost, latency, model, task, prompt version, cache reads | §3, §8.2 | **DONE** — `V14`, written by `ModelRouter`; cache hits are not calls; an unpriced model records null, never zero |
| P0.2 | Model router: per-task routing table, budgets, fallback chain, escalation | §8.1, §5.3, rule 7 | **DONE** — `service/llm/`: `rfp.llm.routes` table, primary→fallback→escalation ladder, 2 attempts per rung with jittered backoff, `tender.budget_usd` breaker (`V15`) checked before each attempt |
| P0.3 | `/fixtures` with the spec's synthetic nasties (merged cells, page-spanning tables, dittos, composites, "or approved equal", rotated scans, Arabic-Indic digits, mixed units, stamps/watermarks, an injection attempt) | §9 | **DONE (synthetic half)** — 10 fixtures, documents declared in JSON and generated, golden labels in JSONL. The real anonymized tenders §9 also asks for are still missing and cannot be synthesised |
| P0.4 | `/contracts` JSON Schemas for the Line, Product and Match contracts | §13A | **DONE** — draft 2020-12, `additionalProperties: false` throughout; `ContractSchemaTest` validates the spec's own Appendix A examples and asserts the rules bite (no span → reject, price on a Product → reject, `offered: null` → must be UNVERIFIABLE with a cause) |
| P0.5 | Harness runner + metric computation (line coverage, field accuracy, top-1/3, review rate, verdict accuracy, false-confident rate, cost and wall-clock per tender) | §9 | **DONE (extraction half)** — line coverage, field accuracy, false-confident rate, cost and wall-clock, with gates and a committed baseline. Matching and verdict metrics (top-1/3, NOT_FOUND precision, verdict accuracy) wait for P3/P4, which is what produces matches to score |
| P0.6 | CI running the harness on every PR touching prompts, models, retrieval or pipeline code, with regression gates | §9 | **DONE** — `.github/workflows/ci.yml`: backend suite (the gate is a test, so it runs locally too), frontend lint/test/build, and a Postgres job that applies the migrations and boots the app, which is the only check that the bean graph resolves |

Note: the one-off `ModelComparison` test tool measures extraction coverage and cost per model. It is the seed of
P0.5, not a substitute for it.

Two things P0.2 deliberately leaves open, because they are measurements rather than code:

- **The routing table ships empty.** `rfp.llm.routes` is `{}`, so every task still runs on the configured
  provider. The spec's own anchors (§8.1) are mid-2026 and the only measurements we have are from
  `ModelComparison` on catalog pages 17–29. Filling the table is a P0.5 output: route a task once the harness
  says which model passes it and at what cost, not before.
- **The import budget is 0 (off).** §5.3 sets a budget per tender and none per import, and inventing a ceiling
  would stop real imports for a number nobody measured. The breaker is built and tested; the number comes from
  the harness.

One gap P0.6 has to close: there is no Spring context test anywhere in the repo, so the bean graph is only
verified by the application actually starting. The router adds four beans to it.


### P0 exit criterion: met

§10's exit for P0 is *"harness runs end-to-end on a stub pipeline"*. `HarnessTest` runs it: the fixtures load
from `/fixtures`, the documents are built into real .xlsx/.docx/.pdf bytes, `StubPipeline` parses those bytes
with the production `DocumentParsingService`, the §9 metrics are computed from what it produced, and the gates
return a verdict. Nothing in that path is stubbed except the pipeline.

The stub's numbers, which are the committed baseline:

| | value | spec target |
|---|---|---|
| line coverage | 82.43% | ≥99% (§10 P2) |
| field accuracy | 49.60% | "≥ target", to be set from real tenders |
| false-confident | 96.43% | ≤2% (§9 headline) |
| cost | $0 | — (no model call) |

They are bad on purpose. The stub is a regex parser with no classifier, so nearly every line it answers is wrong
in some field while being reported unflagged — which is exactly what a 96% false-confident rate should look like,
and is the evidence that the metric is measuring something rather than reading 0% because nothing was checked.

Two gates therefore run side by side, and the distinction matters: **`Gates`** holds the spec's absolute targets
and is reported but cannot block yet — gating on a finished pipeline's numbers today would mean a permanently red
build, which teaches a team to ignore the build. **`Baseline`** blocks: whatever the numbers are, they may not
get worse, per fixture as well as in total. §9's "must not increase, ever" applies to the false-confident rate
from this commit on.

Re-baselining is deliberate: `HARNESS_REBASELINE=true mvn test -Dtest=HarnessGateTest` rewrites the file and the
diff has to be committed and reviewed.

## P1 — catalog vertical slice

Exit: §4.4 acceptance criteria met on the pilot principal (≥95% classified, ≤1% audited attribute error on a
100-record sample, decoder suite green, ≥90% datasheet link).

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P1.1 | `product_attribute` with per-value provenance, `source_anchor`, `value_canonical`, `confidence`, precedence merge | §3, rule 4 | **DONE** — V16 tenancy (`@TenantId` on every scoped entity), V17 `product_attribute` with DB-enforced invariants, `AttributeMerge` precedence. RLS deferred, see Product decisions |
| P1.2 | Source tiers T0 (distributor file defines the SKU universe), T1/T2 (BMEcat/FAB-DIS/Icecat), decoder packs with ≥30-case suites | §4.1 | **PARTIAL** — T0 price-list parser, T1 BMEcat-ETIM mapper (XXE-hardened, unknown ETIM codes staged not guessed), T2 decoder engine with the Schneider ComPacT NSX pack (39 cases, suite enforced at load). FAB-DIS, Icecat and GUDID mappers are written and checked against published files and live responses. **No mapper is connected to an upload yet**: T1 attaches to the SKUs a T0 file defines, and no real T0 file has been loaded |
| P1.3 | A2 triage (text coverage, table density, language, rotation → route) | §4.2 | **DONE** — `DocumentTriage`, deterministic. A page with no text is routed by whether it carries an *image*: a scan needs vision, a blank page needs nothing, and character count alone cannot tell them apart |
| P1.4 | A3 T3 parse with cell anchors and header schema induction | §4.2 | **DONE, in the ingest path, verified against docling-serve 1.43** — `CatalogAnchorService` anchors every imported spec to its table cell, or to its page when the cell is unclear. Docling supplies anchors, not values: see *Docling, measured* below. `HeaderSchemaInduction` is built but not used as a source of products, for the same reason |
| P1.5 | A6 deterministic validators (plausibility bounds, required-attribute completeness, MPN format, cross-field consistency, anchor presence) | §4.2 | **DONE** — `CatalogValidator`, no LLM (§8.1 code-only row). Several tests pin down what must *not* be flagged, since "the reviewer touches only flagged records" fails equally in both directions |
| P1.6 | A7 review queue + reviewer UI with rendered source crop | §4.2 | **DONE** — `CatalogReviewService` + `/admin/catalog-review` (keyboard-first, §13E) + `SourceCropRenderer`. Needed §4.2 **A1** as well: `DocumentStore` content-addresses source files (V19 `document`), because until now a catalog was parsed and discarded and every anchor pointed at a file nobody kept |
| P1.7 | A8 publish: precedence merge, version increment, index refresh | §4.2 | **DONE (merge and diffs)** — `CatalogPublisher` applies the precedence merge and raises `catalog_diff` rows (V18); a refusal that agrees with the catalog raises nothing, because a queue of non-events trains reviewers to ignore it. Index refresh waits on the indexes (P3) |
| P1.8 | A5 classify by alias → embedding centroid → selection-only LLM over top-10 | §4.2, §8.1 | **DONE, in the ingest path** — `ClassMatcher` and `ClassResolver` with self-hosted bge-m3; see *Embeddings, measured*. The model still *names* classes during extraction and a name nothing matches still creates a class; §8.1 would send it to review instead |
| P1.9 | A4 completion: Arabic-Indic digits, range parsing (`63–100 A` → num/num_hi), locale decimals | §4.2 | **DONE** — `ValueNormalizer`: Arabic-Indic and Extended digits, U+066B/U+066C separators, ranges with comparator (`min. 25 kA` is `gte`, not `eq`), decimal style by document locale, dual ratings refused |
| P1.10 | §4.4 acceptance measurement and per-principal gating | §4.4 | **DONE (the gate); UNMEASURABLE here** — `AcceptanceGate` computes classification, datasheet coverage, completeness and decoder-suite status, and **refuses to pass with no human audit**: §4.4's ≤1% attribute error is checked against source PDFs by a person, and nothing in the database substitutes. An audit under 100 records is reported insufficient, not extrapolated |


### P1 exit criterion: not reachable from here

§4.4 gates a principal on four numbers, and `AcceptanceGate` computes them. Two of the four cannot be satisfied
by writing code:

- **≥95% of T0 SKUs classified** needs T0 SKUs. No distributor price list has been loaded, so the denominator is
  zero — and the gate deliberately fails 0/0 rather than reading an empty catalog as fully classified.
- **≤1% audited attribute error on 100 records** needs *"a random 100-record sample checked against source
  PDFs"*, by a person. The gate records what an audit found and refuses to pass without one.

The other two are satisfiable today: the decoder suite passes, and datasheet coverage is computable once a class
has SKUs with datasheets.

So P1 is **built but ungated**. What it needs is not more code:

1. A real T0 price list from the pilot principal, which §4.1 makes the thing that defines the SKU universe.
2. A labelling session with the pilot's sales engineer — which §9 points out is *also* a discovery activity, not
   just a QA chore.

### Where this stands (2026-12-24)

**Every P1 deliverable is built.** This session added Docling to the ingest path (PR #26), a fix to the review
queue (#27), the FAB-DIS, Icecat and GUDID mappers (#28), and A5's embedding rung.

**P1's gate still cannot pass**, and code will not change that: no T0 price list has been loaded and no 100-record
human audit exists. See *P1 exit criterion: not reachable from here* above.

**What the next session should know:**

- The feed mappers (T1), price-list parser (T0) and decoders (T2) are not connected to an upload. T0 comes first,
  because it defines the SKUs the others attach to.
- Actions is still billing-locked, so PRs are merged on local results. In this session that had hidden two faults on
  `master`: the app did not start with its default configuration, and one file did not compile.
- `rfp.tenancy.strict` is still off and must be on before a second tenant is onboarded.
- Products imported earlier have no source anchors until their catalog is uploaded again.

### Docling, measured (2026-12-24)

Run against `docling-serve-cpu:v1.43.0` on pages of the Grainger catalog. The recorded response the client was
first written against was wrong in ways only a live server shows: the synchronous endpoint gives up after 120
seconds, cell boxes are measured from the top of the page and not the bottom, and the table option is called
`table_mode`. All three are fixed.

**Markdown tables against the plain text we send now.** Same instructions, same small model (Claude Haiku), only
the format differs. Scored on five printed fields per product (model number, RPM, voltage, amps, efficiency) for
the rows a script could read unambiguously off the page.

| Page | Format | Input tokens | Values right | Products fully right |
|---|---|---|---|---|
| 17 | plain text | 4,777 | 360/370 | 64/74 |
| 17 | Docling Markdown (fast; accurate failed) | 13,043 | 253/370 | 21/74 |
| 19 | plain text | 5,119 | 156/160 | 28/32 |
| 19 | Docling Markdown (accurate) | 7,389 | 146/160 | 20/32 |

**Not adopted**: it costs more and gets more wrong. Two pages and one model is a small sample, and token counts use
OpenAI's `o200k_base` tokenizer as a stand-in; but the cause is visible in the Markdown itself, where values sit in
a neighbouring product's row, and no model can undo that. A catalog with ruled tables could turn out differently,
so measure again before assuming this holds for another principal.

**Speed.** One to seven minutes per dense page on a CPU, depending on load, so a 200-page import has its products
in minutes and its cell anchors hours later. A GPU build would change that. The accurate model also gave up on
three of five pages (1,024-step decode limit); those are retried with the fast one.

### Embeddings, measured (2026-12-24)

Four multilingual models, self-hosted on a CPU, asked to place products among the 183 classes of the imported
Grainger catalog. Arabic is 25 class names translated by hand with nothing else to go on, the hardest case.

| Model | English products, top 1 | Arabic names, top 1 / top 10 | Texts per second |
|---|---|---|---|
| multilingual-e5-small | 91% | 8% / 28% | 13 |
| multilingual-e5-base | 91% | 12% / 36% | 12 |
| paraphrase-multilingual-MiniLM | 89% | 12% / 32% | 40 |
| **bge-m3** | **92%** | **36% / 68%** | 3 |

**bge-m3 is the choice, for Arabic.** Its speed does not matter here: a class is embedded once. Given the name *and*
three products, as an import has, it ranked the right class first in 15 of 15 respelled names and 25 of 25 Arabic
names (the products being English). Speeds were measured on a busy machine and are only comparable roughly.

**Similarity must not decide alone.** With the right class removed, bge-m3 (margin 0.05) still filed 31 of 116
into a neighbour at a floor of 0.80, 6 at 0.90, and none at 0.95. The bar is therefore 0.95, and nearly every new name goes to the
model, which chooses from the ten nearest or abstains: one call per new name, remembered as an alias.

Not tested: alphanumeric codes, which §4.1 also asks for, and products described entirely in Arabic; the catalog has
none. Both matter for product search (P3.2) and should be measured before this model is reused there.

### What P1 did not build

- ~~P1.4's Docling-based T3 parse with cell anchors~~ — **built**: `DoclingClient` against self-hosted
  `docling-serve`, now a service in `docker-compose.yml`, with no hosted default anywhere in the code because
  §4.2 A3 requires that catalogs never leave Specta infrastructure. Wired into the ingest path and verified against a
  running container; see *Docling, measured*. Products imported before this have no anchors until their catalog is
  uploaded again, which reads the model's answers from the chunk cache and so costs nothing.
- ~~**A reviewed value does not reach the matcher.**~~ **Fixed with P3.1**: the match index reads both, and a published or reviewed value wins. Review writes `product_attribute`, and the matcher still reads
  `product.attributes`, which the next import overwrites. This was invisible while the table was empty; it belongs
  with P3.1, which moves the matcher onto the attribute rows.
- ~~The reviewer UI (P1.6)~~ — **done**, together with A1 document storage, which it turned out to require: the crop needs
  the original file, and nothing was keeping one.
- ~~The embedding rung of A5 (P1.8)~~ — **done**, without pgvector: one vector per class needs no index.
- ~~FAB-DIS, Icecat and GUDID mappers (P1.2)~~ — **done**. FAB-DIS 3.0 was written from one manufacturer's published
  file and the 2.3 manual, because the 3.0 manual is sold; how 3.0 writes a range is therefore assumed to be 2.3's way.

## P2 — tender extraction E1–E6

Exit: line coverage ≥99% on 3 real BOQs; field accuracy at target; review rate and cost measured.

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P2.1 | Full Line Contract (`source` anchor, verbatim `raw_text`, per-field confidence, `source_span`, `brand_mentions`, `equal_allowed`, `standards[]`, `inherit_from`, `composite`, `skip_record`) | §5.1 E3, §13A | **DONE** — `tender_line.extracted` (V22), checked against the schema in a test; anchors and raw text come from code, not the model |
| P2.2 | E4 validators V1–V7, above all V1 row reconciliation and V2 span grounding | §5.1 | **DONE** — `TenderInterpreter`, `LineValidator`. V6 flags composites and lists their parts; splitting is left to a person |
| P2.3 | E2 deterministic structural parse: header detection, merged-cell propagation, hidden rows, table stitching | §5.1 | **DONE** — `TenderStructureParser`: numbered rows with anchors, from pdf, xls(x) and doc(x). PDF lines come from PDFBox and not Docling, which ran rows together when measured |
| P2.4 | E1 triage per page | §5.1 | **DONE** — the format is read from the bytes; each PDF page goes to the text parser or is listed for vision, garbled text layers included. Those pages are transcribed one at a time by a vision model |
| P2.5 | E5 targeted re-verification of low-confidence fields against the anchored region | §5.1 | **DONE** — `LineVerifier` for doubtful values, `PageTranscriber.confirm` for scanned rows |
| P2.6 | E6 review routing: flagged lines, side-by-side crop, bulk accept, write-back as `provenance='human'` | §5.1 | **DONE** — `/rfp/[id]/review`, for the tender's owner. No `audit_event` table yet; the line records who settled it and when |
| P2.7 | §5.3 cost guards: `tender.budget_usd`, 80% alert, 100% stop, partial delivery | §5.3 | **DONE** — window answers cached (V23), a spent budget keeps what was read and lists the rest as open lines, spend shown in `extraction_report`. The 80% alert is a log line only |
| P2.8 | Windowed reading of the whole document, no truncation | §5.1 | **DONE** (PR #14) |
| P2.9 | Word tables read, not dropped | §5.1 E2 | **DONE** (PR #14) |

### Tender extraction, measured (2026-12-25)

The production pipeline on the ten synthetic fixtures, with Claude Haiku's recorded answers:

| | stub | pipeline | spec target |
|---|---|---|---|
| line coverage | 82.43% | **100%** | ≥99% |
| field accuracy | 49.60% | **98.41%** | not set |
| false-confident | 96.43% | **4.62%** | ≤2% |
| review rate | — | 10.77% | to be measured |

**These are not evidence about real tenders.** The fixtures are ours, 65 lines in all (the stub cannot read the scanned one), and the prompt was revised once
after seeing its misses on them. The answers came from Haiku subagents rather than API calls, so there is no token
or cost figure either. The false-confident rate is three lines, all of them wording: two descriptions, and one
missing `material` where the class name already says copper.

Two checks came out of looking at misses, and neither is in the spec. An attribute named in another unit
(`airflow_cfm`) was silently compared with nothing. And a figure the model leaves out ("100 x 50 mm") was invisible to
every check on what it *did* return; it is now flagged, at a cost of one extra reviewed line.

**The second look (E5)** has only been exercised on the scanned fixture, where it confirmed all four rows. No recorded
answer had a value below the confidence floor, so for text rows it is covered by unit tests alone.

**Scanned pages** are typed out by a vision model (`PageTranscriber`) and then go through the same checks as any
other row. The one scanned fixture is clean, computer-drawn text, so it shows that the path works and nothing about
real scans. Known gap: a page with real text *and* a picture of a table is read as text only, and nothing says so.

### P2 exit criterion: not reachable from here (2026-12-25)

Every P2 deliverable is built (PRs #31-#36). §10's exit is *"line coverage ≥99% on 3 real BOQs; field accuracy at
target; review rate and cost measured"*, and each part of it needs something the synthetic fixtures cannot give:

1. **Three real BOQs**, anonymised, with labels a sales engineer has checked. Row accounting makes 99% coverage
   likely by construction, but only of the rows the parser sees, and real layouts are what will test the parser.
2. **A field-accuracy target.** The spec leaves the number open; it is a product decision to take with those results.
3. **Cost and review time**, which need real API calls and a person at the review screen. Both are recorded per
   tender now (`extraction_report`, `reviewed_at`).

Known gaps: text beside a picture of a table on one page; prices printed in PDF rows whose columns are not recognised
do reach the model; item numbers that Word generates automatically are not in the file's text, so such lines get
`#1`, `#2`; parts split from a composite line need their class entered by hand.

## P3 — matching M0–M3

Exit: top-3 at target on 100 labeled lines; zero out-of-set IDs.

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P3.1 | M1 hard filter compiled to SQL over canonical units, eligible/unverifiable split, relaxation ladder, `safety_critical` never-relax | §6.2 | **DONE** — `HardFilter` + `RelaxationLadder` over `product_index` (V25). `safety_critical` is decided by name until someone sets it; that list (`SafetyCritical`) needs an engineer's eye |
| P3.2 | M2 hybrid retrieval: tsvector + pg_trgm ∥ pgvector, RRF(k=60), top-50, family collapse | §6.3 | **DONE** — `ProductRetriever` (V26), ordering products that already passed the filter. Vectors are compared in the application, not with pgvector |
| P3.3 | M3 rerank + explain: selection-only LLM over a grounded ID set, abstain, schema repair | §6.4 | **DONE** — `Reranker`. `estimateAcceptance` still picks the BEST_ACCEPTANCE variant and shows a percentage; replacing it changes what users see, so it waits for a product decision (D1, D2) |
| P3.4 | M0 class scoping: alias → centroid margins → τ_class → selection-only LLM → crosswalk | §6.1 | **DONE** except the crosswalk, which needs a second classification system to cross to — `ClassScoper` |
| P3.5 | Brand / "or approved equal": principal lock, cross-principal widening, alternates labeling | §6.2 | **DONE** — a mandatory make is kept to, or the line is `brand_not_carried` with labelled alternatives |
| P3.6 | pgvector in the database image and an embedding choice benchmarked on Arabic | §3, §12.6 | PARTIAL — pgvector is not needed, since only filtered products are compared; bge-m3 chosen for classes (see *Embeddings, measured*); codes and Arabic product text still to be measured, and pgvector is missing, also from the local Postgres 18 |

### P3 exit criterion: not reachable from here (2026-12-25)

P3 is built (PRs #39-#43). §10's exit is *"top-3 ≥ target on 100 labeled lines; zero out-of-set IDs"*. The second half is
met by construction and tested with a model that names foreign ids in every answer. The first needs 100 lines from real
tenders, labelled by a sales engineer against the catalog, and a target, which is a product decision.

`MatchingHarnessTest`, 100 synthetic lines and 240 synthetic products: 0 of 75 lines called matched do not comply, all 75
that have an answer get one, and the product a line was written from is in the first three for 73 of 75 (first for 56).
Those two figures are with a useless model, so they are retrieval alone; how much a real one adds is unmeasured.

On a copy of the real catalog (19,127 products): 9 s to build the match index once, 42 ms to filter the largest class.

For a person to decide: the list of safety properties (`SafetyCritical`), and whether the `BEST_ACCEPTANCE` variant and its
percentage go (D1, D2: a model scores acceptance and is shown the price).

## P4 — verdicts, confidence, corrections

Exit: verdict accuracy on labeled attributes; a correction demonstrably changes the next run.

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P4.1 | §6.8 correction capture: "Remember this?", `learn_scope`, reason codes, alias/rule derivation, conflict check | §6.8 | **DONE** — `CorrectionService` (V30). A synonym taught in one tender changes the result in another user's next one (`MatchingDbTest`). The offline ranking step waits for about 500 corrections |
| P4.2 | M5 confidence (weighted signals) + calibration + `auto_suggested`/`needs_review`/`NOT_FOUND` routing | §6.7 | **DONE**, calibrated on synthetic lines only — `MatchConfidence` (V31). At the bar of 0.75, 42 of 75 synthetic lines are suggested without a question, all 42 with the very product meant; below 0.7 it is 8 of 24. `/admin/match-quality` recalibrates on real decisions, and needs about 150 |
| P4.3 | Line-level verdict with fail-safe aggregation; `safety_critical`, `required_for_compliance` | §6.5 | **DONE** — `ComplianceChecker` (V28), used by the matcher, the proposal search and overrides alike. All 1,650 verdicts of the matching harness are as labelled. Nothing in the UI sets `required_for_compliance` |
| P4.4 | `range_contains` and `superset` match ops | §3, §6.5 | **DONE** in the filter (V25); no class uses `superset` yet, and nothing in the UI sets it |
| P4.5 | §6.6 rules engine: predicate DSL, exclude/require/prefer/bundle, scoping, priority, kill switch, audit | §6.6 | **DONE** — `RuleEngine` (V29), admin API `/admin/match-rules` |
| P4.6 | Review UI for lines | §6.7 | **DONE** — `/rfp/[id]/products`: route filter, verdicts, alternatives, search, "Remember this?", accept green lines together; admin screen `/admin/matching` |
| P4.7 | Per-attribute deterministic verdicts in pure code | §6.5 | **DONE**, incl. ordered lettered scales (`OrderedSpecScales`) |

### P4 exit criterion: half met (2026-12-25)

P4 is built (PRs #44-#48). §10's exit is *"verdict accuracy on labeled attrs; a correction demonstrably changes the next
run (alias round-trip)"*.

- **The round trip: met.** A synonym taught in one tender decides the line in another user's next tender, and switching it
  off takes that back (`MatchingDbTest`, and by hand on the running app).
- **Verdict accuracy: met on synthetic labels only.** 1,650 of 1,650 verdicts of the matching harness are as an
  independent oracle labels them. Labels by a sales engineer on real lines are still missing.
- **Calibration rests on synthetic lines.** The bar of 0.75 lets 42 of 75 through, all with the very product meant. The
  target of at most 2% overturned needs about 150 real decisions before it says anything (`/admin/match-quality`).

Not built: training a ranking on corrections (§6.8, 3) waits for about 500 of them; `required_for_compliance` and
`safety_critical` have no screen; a rule with combined conditions can only be written through the API. Open: the safety
list and the `BEST_ACCEPTANCE` variant (see P3).

## P5 — document preparation

Exit: a pilot engineer says "I would submit this" on a historical tender.

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P5.1 | Compliance & deviation matrix (.xlsx + .docx) | §7 | **DONE** — `ComplianceMatrix`; remarks are phrased by code, not by a model |
| P5.2 | Submittal pack: cover letter, TOC, cut sheets, deviation schedule, gap report | §7 | **DONE** — `SubmittalPack`, `LetterWriter`; data sheets are in `product_datasheet` (V33), per tender or shared by an admin |
| P5.3 | Traceability appendix + JSON sidecar | §7 | **DONE** — last part of the pack, and `source-trail.json` |
| P5.4 | Template system with strict placeholder contract, hard-fail on unresolved, RTL runs | §7 | **DONE** — `TemplateContract`, `Templates` (V35) for letter, matrix and quote; the pack keeps the built-in layout |
| P5.5 | Output metadata embedding input hashes for byte-reproducibility | §7 | **DONE** — a revision keeps its snapshot, and rendering it again gives the same bytes |
| P5.6 | Quote workbook with the unit-price column left empty | §7 | **DONE** |

### P5 exit criterion: open, it needs a person (2026-12-25)

P5 is built (PRs #49-#54). The exit is a pilot engineer saying *"I would submit this"* on a historical tender. Nobody has seen
these documents on real data: they were checked on made-up tenders, in Word, Excel and as drawn pages, in both languages.

- **What an engineer should judge first:** the order and wording of the pack, the Arabic wording, and whether the gap report is
  something they would hand over or keep.
- **Older imports have no sources.** A value imported before anchors existed has no source on file, so documents that use it stay
  drafts until the catalog is imported again or a reviewer confirms the value. Word catalogs never get anchors.
- **Property labels are English** in Arabic documents, because a definition has one label.
- **No paid call was made.** How well a real model writes the letter is unknown; the checks on it, and the plain letter behind it,
  are tested.

## P6 — refresh, batching, cost, hardening

| # | Deliverable | Spec | Status |
|---|---|---|---|
| P6.1 | §4.3 refresh as staging + diff + classification + human resolution, replacing the silent scheduled overwrite | §4.3 | **DONE** — `CatalogRefreshService` (V36), `/admin/catalog-review`. The refresh is an upload: the crawler stays off, so no job fetches editions, and the screen lists the suppliers due for a check |
| P6.2 | Staleness surfaced on verdicts | §6.5 | **DONE** — `CatalogAge`: verdict, report, quote, matrix and submittal, after 90 days |
| P6.3 | Batch API, prompt caching, cost tuning | §8 | **DONE (built)** — prompt caching for repeated tasks, batches for catalogs (V38, off by default), real prices and `/admin/costs`. Tuning the routing table needs paid measurements |
| P6.4 | Golden gates green in CI | §9 | **DONE (locally)** — every step of the workflow's backend job passes in a Linux container on an empty Postgres; GitHub itself has not run it because of the billing lock |

### P6 exit criterion: half met, the rest needs others (2026-12-25)

The exit is *cost per tender within budget; CI gates green* (PRs #55-#58).

- **CI gates:** green on this machine under the same conditions as CI. The repository's owner has to lift the billing
  lock on GitHub Actions before GitHub can say so.
- **Cost:** a tender stops at its budget, apart from the calls under way, and every current Claude model has a price. No paid tender has
  been run, so there is no measured cost. The spec's own estimate is well under the $3 default. `/admin/costs` shows
  the real figure after the first tenders.

---

## Doctrine violations to repair (not phase-gated — they contradict §0/§11 today)

| # | Violation | Where | Rule |
|---|---|---|---|
| D1 | Price is built into an LLM prompt, and the model is asked to weigh "price competitiveness" | `LlmService.kt:594,609`; callers in `ProposalService` | rule 9 |
| D2 | An LLM selects the product on an unbounded 0–100 scale | `ProposalService.selectBestAcceptance:137` | rules 1–3; §10 "replace" |
| D3 | A web crawl writes `product_price` | `CrawlReconciler.upsertPrice:217` | rule 9, §4.1 |
| D4 | The catalog prompt asks the LLM to emit prices | `LlmService.kt:358-365` | rule 9 |
| D5 | Crawling-for-discovery (frontier, link discovery, LLM page classifier, headless renderer) | `service/crawl/` ~3,900 lines | §11 non-goal; §4.1 confines T5 to fetching a datasheet for a named MPN |
| D6 | Pricing automation: a `CHEAPEST` proposal variant selected by price | `ProposalService.selectCheapest:157` | §11 non-goal |

D5 is the largest and best-engineered subsystem in the repo. Deleting it is a product decision, not a technical
one; the spec's position is that scraping is not a source of truth. **Decided 2026-12-24: switched off, not
deleted — see Product decisions below.**

## Product decisions

### The web crawler: switched off, kept in the tree (decided 2026-12-24)

D3 and D5 above are both the crawler. The decision is to **stop running it, without removing it**: the code
stays, and `rfp.crawler.enabled=true` brings it back.

Off is enforced at every route that would fetch a supplier page, not only at the button:

| Route | Off behaviour |
|---|---|
| `POST /suppliers/{id}/catalog/scrape` | 409 with the reason; no run is created |
| `CrawlCoordinator.enqueue` / `processBatch` / `resume` / `retryFailed` | `CrawlerDisabledException` |
| `CrawlBatchJob` (every 5 s) | returns without claiming a URL |
| `CatalogRefreshJob` (nightly) | returns without enqueuing |
| `ScrapeService.runScrapeJobAsync` (legacy Playwright path) | logs and returns |
| Frontend scrape controls | hidden (`NEXT_PUBLIC_CRAWLER_ENABLED`) |

What deliberately stays available: reading a crawl run (`GET /crawl-runs/{id}`) and **cancelling** one. A run
that was queued before the switch was thrown still has to be visible and stoppable; refusing to cancel it would
strand it.

The guard lives in `CrawlCoordinator` itself, not only in the controllers, so a new call site cannot bypass it.
`rfp.scraper.adaptive-enabled` still chooses *which* crawler — it only has meaning once `rfp.crawler.enabled`
is true.

This closes D3 and D5 in behaviour: no crawl runs, so nothing writes a price from a web page. The code remains
a doctrine violation on paper (§11), and the rows the earlier trial crawl wrote are still in the database —
whether to delete the subsystem and purge crawler-sourced products is a further product decision, not taken.

### Tenancy: ORM-enforced now, row-level security deferred (decided 2026-12-24)

`tenant_id` is on every tenant-scoped table (V16) and scoping is enforced by Hibernate's `@TenantId`, which both
filters reads and populates writes — so a repository method that forgets a `WHERE` clause cannot leak.

Postgres **row-level security is deliberately not enabled**, and that is a real gap rather than an oversight. RLS
would add enforcement beneath the ORM that survives a raw query — including a raw `JdbcTemplate` call, which
`@TenantId` cannot see.

The reason it is deferred is narrower than "it cannot be tested". Five `@DataJpaTest` classes do run against the
real local Postgres (`@AutoConfigureTestDatabase(replace = NONE)`), and they applied V16 and V17 and caught the
tenancy wiring fault described below, so migrations and ORM scoping *are* verified. What those tests cannot
verify is RLS specifically: they connect as `rfp`, which owns the tables, and an owner bypasses row-level
security unless the table is set to `FORCE ROW LEVEL SECURITY`. Turning that on changes behaviour for Flyway and
for every connection in the application at once, with "every query silently returns nothing" as the failure mode,
and the CI job that would boot the application against a clean database is blocked on the account's billing lock.
It belongs in a change that can be run against a live database and watched, with a dedicated non-owner
application role.


**The wiring fault worth remembering.** The resolver is named as a *class* in `application.yml`
(`hibernate.tenant_identifier_resolver: com.rfp.tenancy.TenantContextResolver`) so that Hibernate instantiates it
itself. Supplying it as a Spring bean — tried as both `@Configuration` and `@AutoConfiguration` — works for the
application and fails for every `@DataJpaTest` slice, because a slice loads only its own curated configurations.
A `SessionFactory` built from `@TenantId` entities with no resolver does not degrade gracefully; it refuses to
open a session at all, and all 39 database-backed tests failed with *"configured for multi-tenancy, but no tenant
identifier specified"*. `rfp.tenancy.strict` therefore lives on `TenantContext` and is applied at startup by
`TenancyStrictMode`, since Hibernate cannot be handed an injected flag.

Three consequences, recorded so they are not rediscovered:

- **`rfp.tenancy.strict` is off.** A Hibernate session opened with no tenant in context falls back to the default
  tenant and logs a warning. With one tenant that fallback is a no-op; with two it is a leak. **It must be
  switched on before a second tenant is onboarded**, and each warning in the log names a path still to be scoped.
- **Usernames are globally unique, not per tenant.** Login happens before any tenant is known — the credential is
  what identifies the tenant — so `app_user` is the one tenant-scoped entity without a `@TenantId` discriminator,
  and `AuthController` looks the user up globally. This is the reversible direction: narrowing a unique
  constraint later is a migration, widening one is a data merge.
- **Tokens issued before tenancy are invalid.** They carry no `tenant` claim, and treating a claimless token as
  the default tenant would grant access to a tenant the token never named. Holders log in again, as they already
  must after a role change.

### T0 origin and `sellable` (decided 2026-12-24)

§4.1 requires every golden-catalog product to originate from a T0 distributor row. The database holds ~19,127
products from the Grainger PDF (T3) and none from a T0 file, so enforcing that today would shelve the whole
catalog.

Decision: **`sellable = null` stays matchable, and every proposal line sourced from such a product carries a
visible "supplier has not confirmed this SKU is sellable" note.** `sellable = false` is excluded. The flag makes
the gap undeniable instead of invisible, and the choice reverses to strict §4.1 the moment a real price list is
loaded.

`sellable` itself may only ever be written by a T0 source: `AttributeMerge.mergeSellable` refuses it from
`decoder`, `llm_parse` and `scrape`, and null stays null rather than becoming false — "we cannot confirm" is not
"we do not sell it", and collapsing the two silently drops the product from every match.

## Tenancy

Done with P1.1 (V16), ahead of `product_attribute`, because retrofitting a tenant discriminator after the
attribute layer ships means rewriting far more rows and far more queries — and every query written in between
would be written without it. See *Tenancy: ORM-enforced now, row-level security deferred* above for what was and
was not done.
