# AGENTS.md

This file provides guidance to Codex and other coding agents when working in this repository. It mirrors `CLAUDE.md` — keep the two in sync.

---

## Project Summary

Jordan-focused procurement platform ("Specta"). Users upload a tender/RFP document (PDF/Word/Excel); an LLM extracts requirement lines, a deterministic engine matches them against per-supplier product catalogs, and the system generates three ranked proposal variants plus PDF/XLSX exports. Supplier catalogs are populated by uploading a catalog file. A website crawler exists but is **switched off** (`rfp.crawler.enabled`, default `false`) by the product decision of 2026-12-24 — see `docs/specta-build-plan.md`.

Jordan defaults are constraints, not suggestions: JOD currency fallback, Arabic/UTF-8 throughout.

---

## Commands

### Backend (Spring Boot 3.2.5 + Kotlin 1.9.25, Java 21, Maven)

**There is no Maven wrapper in this repo.** Use a Maven install directly, and make sure `JAVA_HOME` points at a JDK 21 — the default JVM on this machine is older and Surefire fails with "class file version 65.0".

```bash
cd backend

# Windows (known-good Maven install)
C:\tools\maven\apache-maven-3.9.8\bin\mvn.cmd test

# All tests / single class / single method
mvn test
mvn test -Dtest=MatchingEngineServiceTest
mvn test -Dtest=LlmServiceTest#extractCrawlProductsRejectsOversizeResponse

# Run locally (needs PostgreSQL on localhost:5432)
mvn spring-boot:run

# Build JAR, inspect migrations
mvn clean package -DskipTests
mvn flyway:info
```

Surefire runs with `forkCount=0` — tests share one JVM, so avoid global mutable state in tests.

### Frontend (Next.js 16 App Router + React 19 + TypeScript + Tailwind v4)

```bash
cd frontend
npm run dev                                   # http://localhost:3000
npm run build                                 # type-check + build
npm run lint
npm test -- --watchAll=false                  # all tests
npm test -- src/__tests__/ReportTable.test.tsx  # single file
```

### Full stack

```bash
docker compose up --build        # postgres + backend + frontend
docker compose up db -d          # just Postgres (rfp/rfp/rfp on 5432) for local dev
```

Env vars (`.env` in repo root, see `.env.example`): `JWT_SECRET` (≥32 chars), `RFP_LLM_PROVIDER` (`anthropic`|`openai`|`deepseek`), and a key per provider — `RFP_LLM_ANTHROPIC_API_KEY`, `RFP_LLM_OPENAI_API_KEY`, `RFP_LLM_DEEPSEEK_API_KEY` — so all three can stay set and switching provider is one line. `RFP_LLM_API_KEY` serves whichever provider has no key of its own. `RFP_LLM_MODEL` and `RFP_LLM_BASE_URL` are optional; blank means the provider's default (`claude-sonnet-4-6` / `gpt-5-mini` / `deepseek-flash`). `RFP_CRAWLER_ENABLED` (default `false`) switches the website crawler on; the frontend mirror is `NEXT_PUBLIC_CRAWLER_ENABLED`. `RFP_DOCLING_BASE_URL` points at the self-hosted Docling service (blank = T3 table parsing unavailable, by design); `RFP_EMBEDDING_BASE_URL` points at the self-hosted embedding service (blank = off); `RFP_DOCUMENTS_DIR` is where registered source files are kept. `RFP_LLM_CATALOG_BUDGET_USD` caps spend per catalog import (0 = off); a tender's own ceiling is its `budget_usd` column. `RFP_CATALOG_BATCH` (default `false`) reads large catalogs through Anthropic's batches, at half the price and within a day.

Admin access is granted by editing the DB directly, then re-logging in (the role is a JWT claim):
`UPDATE app_user SET role = 'ADMIN' WHERE username = '...';`

---

## Architecture

```
Browser → Next.js (3000) → Spring Boot (8080) → PostgreSQL (5432)
                                              → LLM API (Anthropic/OpenAI)
                                              → Playwright / OkHttp (supplier sites)
```

### Two independent pipelines

**A. Catalog ingestion → `product` rows** (per supplier)

1. *File upload* — `POST /suppliers/{id}/catalog/upload` → `CatalogIngestService.ingestFile` (`@Async`) → `DocumentParsingService` (each PDF page ends with a form feed) → `CatalogChunker` splits the text into `rfp.catalog.chunk-chars` chunks → `LlmService.parseCatalogBatch` per chunk (`rfp.catalog.parallelism` concurrent calls, capped at `rfp.catalog.max-chunks`) → `UnitNormalizationService` → upsert `product` + `product_price` (+ `product_price_history` on price change) matched by `attributes.item_no`, then `mpn`, and by name only when a product has neither (catalog names are generic); a part number or name without an order number of the supplier's own may cover several products, one per figure or price printed beside it (`Stated.differsFrom`: words never count), saved in document order with per-chunk progress in `catalog_ingest.step_log`. No answer is taken for complete on the model's word, see *What a page prints* below. A chunk whose answer hits the output limit (`rfp.llm.max-tokens`; `LlmClient.callDetailed` reports the provider stop reason) is continued on the same whole chunk, so table headings stay in view. Chunk results are cached in `catalog_chunk_cache` (key: `sha256(CATALOG_PROMPT_VERSION | model | chunk text)`), so re-uploading a catalog skips unchanged chunks and only asks for rows a cached answer lacks — bump `CATALOG_PROMPT_VERSION` in `LlmService.kt` whenever the catalog prompt changes. A document that prints decimal commas throughout (`DecimalComma`, asked of the whole text) has its figures stored with a point. A failed chunk is skipped; a 400/401/403 LLM error or 3 consecutive failures stop the run. In a first import, only a complete, failure-free run marks this supplier's unseen products `is_stale`, **except** crawler-discovered ones (`canonicalSourceUrl != null`). A later import writes nothing: see *New editions* below.
   **What a page prints** decides, not what a model says about it (`service/catalog/`):
   - `PrintedCodes` finds the order codes in the text without knowing a maker's format. `ChunkReader` holds each answer against them: "no products" about a page of codes, a cut-off answer or a skipped table is asked again **naming the missing codes**, and only products with one of those are taken. Never ask for "the rest" where codes are known: a model repeats its list instead, shifted by a row. Without such codes it goes on after the products given, and a type gets no more ratings than the chunk prints it.
   - At the end `CatalogIngestService.unread` holds the whole document against all products. Five or more missing codes that are a tenth of a page make the import incomplete (log, `complete = false`, "DONE, NOT COMPLETE" on the screen). Pages that are pictures are named in the log and block nothing, because covers are pictures too.
   - `Disputed`: one code printed once and read with two figures keeps neither. The value is left out, so the product cannot be a sure match, and waits as a `catalog_diff`.
   - `DocumentCurrency`: a currency the document does not name is not believed (a model answered JOD for a rupee sign it could not read). JOD is the last resort when none is named; among several, a price nobody can place is left out.
   - `PrintedRows`: what a model read is held against the row its code stands in. The text of a page can lose its rows (on 14 ABB pages 242 of 713 products had a neighbour's current, poles, breaking capacity or price, and the import still said complete). `PrintedPages` keeps where words and lines stand; a property is looked for in the column whose heading names it or states its unit, or in what stands over a block of codes ("N", explained by a small table). It corrects only where all of this holds: the rows are ruled, the text did part code and value (a model that got them in one line is believed), and the value is printed in that column for another row. Loosening any of these three made hundreds of false changes in the Grainger catalog, so measure there before you do. Corrections are in the log; the name is corrected with the value.
   - `SharedPrices`: a price in one cell over several rows belongs to all of them, judged by the lines drawn on the PDF page. Without such lines a row without a price stays without.
2. *Website crawl* — **off by default.** `POST /suppliers/{id}/catalog/scrape` → `CrawlCoordinator.enqueue` when the supplier has an `officialWebsite`, else the legacy `ScrapeService` path. While `rfp.crawler.enabled` is `false` the endpoint answers 409 and nothing fetches a page (see *The crawler switch* below).

**B. Tender processing → report + proposals**

`POST /rfp/upload` → `TenderExtractionService.extract` (`@Async`) → the file is kept (`DocumentStore`, deleted with its last tender) → `TenderStructureParser` reads it into numbered rows (E1–E2, no model) → `TenderInterpreter` shows the model a window of rows at a time and checks the answer (E3–E4) → `tender_line` rows → *automatically chains* into `MatchingEngineService.matchAsync` → `match_result` rows. `POST /rfp/{id}/proposals` then runs `ProposalService.generateProposals` (`@Async`), producing three variants: `PERFECT`, `BEST_ACCEPTANCE`, `CHEAPEST`; its estimates spend from the tender's budget. See *Tender extraction* below.

Tender `status` walks `uploading → extracting → matching → done` (or `failed`; `pending_match` is used to re-run a finished tender). **There is no `/jobs` endpoint** — the frontend polls `GET /rfp/{id}/report` every 3 s (`JobStatusPoller.tsx`) and reads `status`.

### Backend package layout (`com.rfp`)

```
controller/   Auth, Supplier, Rfp, Proposal, Crawl, Admin
service/
  LlmClient.kt / AnthropicLlmClient.kt / OpenAiLlmClient.kt   @ConditionalOnProperty on rfp.llm.provider
  LlmService.kt              all prompts + JSON parsing + response-size guards
  llm/                       model router: routes, client factory, budget breaker, call telemetry
harness/      evaluation harness: fixture loader + document generator, §9 metrics, gates, baseline, stub pipeline
  DocumentParsingService.kt  PDF/Word/Excel → text
  CatalogIngestService.kt    catalog file → products (@Async)
  TenderExtractionService.kt tender file → lines, then chains to matching (@Async); rules in tender/
  MatchingEngineService.kt   deterministic attribute scoring (@Async) — no LLM
  ProposalService.kt         3 proposal variants + LLM acceptance estimate (@Async)
  UnitNormalizationService.kt attribute values → canonical units (unit_conversion table)
  ReportService.kt           quick exports of a tender or a proposal, made by documents/
  documents/                 quote, compliance matrix, submittal pack, cover letter, templates, revisions
  ScrapeService.kt           legacy Playwright scrape; delegates to CrawlCoordinator when adaptive
  crawl/                     adaptive resumable crawler (see below)
domain/       Supplier, Product, ProductClass, AttributeDef, ProductPrice(+History),
              CatalogIngest, Tender, TenderLine, TenderSupplier, MatchResult,
              Proposal, ProposalLine, CrawlRun, CrawlUrl, CrawlProductObservation, AppUser
job/          CatalogRefreshJob (@Scheduled), CrawlBatchJob (@Scheduled, drives crawl batches)
config/       AsyncConfig (taskExecutor + crawlBatchExecutor, ShedLock), SecurityConfig
```

### Adaptive crawler (`service/crawl/`)

Durable, resumable, batch-driven. `CrawlCoordinator.enqueue` seeds the frontier (homepage, `/sitemap.xml`, `/robots.txt`) into `crawl_url`; `CrawlBatchJob` polls `QUEUED` runs every 5 s and calls `processBatch` on a dedicated executor until a terminal state (`COMPLETE`/`PARTIAL`/`CANCELLED`/`FAILED`). Each batch claims URLs atomically, fetches (`CrawlFetcher`: HTTP first, Playwright fallback), parses (`PageParser`), classifies (`CrawlClassifier`, LLM for ambiguous pages), and writes `crawl_product_observation` rows. `CrawlReconciler` turns observations into `product`/`product_price` rows once `CrawlCompletenessService` says the run is complete.

Invariants enforced in code (do not relax them, and never let LLM output override them):

- Budget ceilings in `CrawlRunConfig` are absolute; supplier and per-run overrides may only tighten.
- Only `COMPLETE` runs may increment `crawlMissCount` or set `crawlerStale`. Partial/failed/cancelled runs never mark products stale, and `Product.isStale` (manual admin flag) is never cleared by the reconciler.
- Reconciliation is idempotent; identity keys (`ProductIdentityService`, `mpn:` or `fallback:` sha256) are scoped per supplier.
- SSRF protection lives in `CrawlPolicy` + `ValidatedHttpTransport`: http/https only, host must be within the supplier's registrable domain or an explicit allow-list, DNS results must be public addresses, and each hop is re-validated.

The legacy path still exists behind `rfp.scraper.adaptive-enabled` (`true` in `application.yml` and as the `@Value` default in `ScrapeService`/`CatalogRefreshJob`; set it to `false` to fall back to the inline Playwright scrape). Do not delete the legacy Playwright code during rollout.

#### The crawler switch

Crawling supplier websites to discover products is a non-goal of the build spec (§11), and the product decision of 2026-12-24 was to **stop running the crawler without removing it**: `rfp.crawler.enabled` (env `RFP_CRAWLER_ENABLED`) defaults to `false`, and `true` brings the whole subsystem back. Do not delete `service/crawl/` or the legacy Playwright code.

`CrawlerSwitch` is the one place that decides, and the guard sits in `CrawlCoordinator` itself — not only in the controllers — so a new call site cannot bypass it. Off means nothing fetches a supplier page: `enqueue`/`processBatch`/`resume`/`retryFailed` throw `CrawlerDisabledException`, `POST /suppliers/{id}/catalog/scrape` answers 409, `CrawlBatchJob` and `CatalogRefreshJob` return at their first line, and `ScrapeService.runScrapeJobAsync` logs and returns (both its branches crawl). **`cancel` and `GET /crawl-runs/{id}` deliberately keep working** — a run queued before the switch was thrown still has to be visible and stoppable. On the frontend the scrape controls are hidden behind `crawlerEnabled` (`src/lib/features.ts`, `NEXT_PUBLIC_CRAWLER_ENABLED`); the flag only hides buttons, the backend is what refuses.

`rfp.scraper.adaptive-enabled` chooses *which* crawler and only has meaning once `rfp.crawler.enabled` is `true`.

### Tender extraction (`service/tender/`, spec §5.1)

**Row ids carry the design.** `TenderStructureParser` gives every row an id and an anchor. The model must cite each id once, in a line or in a skip, and code does the counting (V1). Rows it leaves out are asked for once more; any still missing become flagged lines made by code. A row can be read wrongly but cannot disappear. The model is never asked for a page, a cell or the raw text: code derives them from the ids.

- **Structure is code only.** Merged and ditto cells are filled from above and recorded as `inherit_from`. A quantity merged over several rows is *not* repeated. Price columns are left out of everything a model sees (rule 9). PDF rows come from PDFBox lines, not Docling, which ran neighbouring rows together when measured.
- **The quantity column beats the model.** Quantities decide what is ordered, so a difference takes the column's number and flags the line.
- **V2 has two halves** (`Grounding`): the span must be quoted from the row, with digits exact, *and* the value must be stated in the span. The second is not in the spec's wording; without it "120" quoted correctly beside a value of 1200 passes. A decimal may round a fraction no decimal writes out (0.333 for "1/3").
- **A row with an item number and a quantity cannot be skipped**, whatever the model or the document says. Two item numbers in one line are rejected, because the second item would vanish.
- **Whether a substitute is allowed** is decided by the tender's own words (`LineValidator.brands`). A brand with no such words is null and flagged.
- **`Units` converts in code** and returns null for a pair it does not know. The `unit_conversion` table returns the value unconverted there, which compares 4 inches as 4 mm. An attribute named in another unit (`airflow_cfm` for `airflow_m3h`) is mapped to the class's own. So is one named with an extra word (`poles` for `number_of_poles`). A yes-or-no name of another class (`time_delay` on a class whose products say `fuse_action: Time-Delay`) moves to the property it is a value of when the class has exactly one such property; any other borrowed name flags the line `attribute_unmapped`. A figure printed in the row that ends up in nothing extracted flags the line.
- **The model is offered only the properties products of the class state** (`TenderExtractionService.offered`), because a class also defines names nothing uses (`frame_designation` beside `frame`, `bore_dia_m` beside `bore_dia_in`) and a requirement filed there matches nothing. Required and safety properties stay on offer.
- **The second look (E5, `LineVerifier`)** re-reads only values below `rfp.tender.confidence-floor`. The question names the field and never shows the first answer. The same answer clears the doubt; a different one flags `reverification_disagreed` and keeps the first value. It is a check against the source, not a vote (§11 bans those).
- **Scanned pages:** `PageTranscriber` has a vision model type a page out, one entry per printed row, and the rows join the same list in page order. It never interprets. The page is then read again as two enlarged halves; a row the two readings do not agree on to the last digit is flagged `read_from_image`, because quoting from a transcription proves less than quoting from the file. It needs a model that can see (`LlmClient.readsImages`: Anthropic and OpenAI, not DeepSeek); without one the pages are reported as unread. Route it on its own with the task `transcribe_tender_page`.
- **Cost (§5.3):** `CachedWindowReader` keeps every usable answer in `tender_window_cache`, so a repeated run pays only for what changed. When the budget runs out the lines already read are kept, every unread item becomes a flagged line, and matching still runs. Any other failure fails the tender loudly; uploading it again reuses the cached windows.
- `tender_line.extracted` holds the full contract; `attributes` is the matcher's view of it, in canonical units. `needs_review`/`review_reasons` are set by validators, never by the model. Document-level findings and every skipped row are in `tender.extraction_report`.

**Review (E6):** `TenderReviewService` behind `/rfp/{id}/review`, screen at `/rfp/[id]/review`, for the tender's owner. Corrections are stored with `provenance: human` and no span, parsed strictly (as in the catalog review), and the line alone is matched again; existing proposals are not touched and the screen says so. `review_reasons` survives a review because it measures the review rate. A dismissed line moves to the skipped rows, so it stays accounted for. Users see `ExtractionReportView`, never the raw report or exception texts.

**`ExtractionGateTest` replays recorded model answers** (`fixtures/*/recorded.json`) through this pipeline. Answers are keyed by the exact prompt, so changing the prompt, the rows or `fixtures/classes.json` fails the gate until they are recorded again (`TenderAnswerRecorder`, see `fixtures/README.md`). Bump `TENDER_PROMPT_VERSION` with the prompt.

### Matching engine

**No model decides whether a product complies.** Per line (`MatchingEngineService`, rules in `service/matching/`):

- **`MatchIndex`** (`product_index`, `product_index_value`, V25) is derived data the matcher searches. It merges `product.attributes` with `product_attribute` (which wins, so a reviewer's correction reaches the matcher), reads fractions, ranges and `OrderedSpecScales` ranks as numbers, and rebuilds a product when a hash of its sources changed. Readers refresh before searching, so nothing that writes a product has to call it. Bump the number in `HASH` when the reading of values changes. `IndexValue` is where two spellings become one value: `24VAC` is 24 in `coil_voltage_v`, `Three` is 3, `H Series` of `belt_series` is H, a horsepower of 0.33 or 0.333 is 1/3, a fuse of `15/100` A is 0.15, and `match_key` (V39) ignores the spaces and hyphens a writer may leave out. AC and DC are kept apart (`Requirement.current`), and a product that states several voltages (`600V AC/300V DC`, `VoltageRatings`, V40) answers with the one asked for. A range or any other value with several numbers stays text, which is unverifiable rather than wrong. One of several words separated by `;` is enough. A property that names a kind (`type`, `*_type`, `*_style`) may be named more fully by a product (`HardFilter.kind`): `Male Plain` confirms male only because the class also has `Female Plain`, which shows that the rest is a property of its own. Any other longer name (`Copper Clad Aluminium` for copper) is unverifiable, never a full match.
- **`ClassScoper` (M0, §6.1)** decides the class of a line; the model part runs only when it was not read, or was read with little confidence. A person's `class_alias` or `match_alias` in the text decides at once, before the reading of the tender; otherwise a model chooses from ten of the catalog's classes (those of the best text hits, plus the nearest centroids) or none. With no class the whole catalog is searched and the line is never `matched`; with no requirements either, hits are only alternatives. When no product of a special class answers everything (`Class RK1 Fuse`), `MatchingEngineService.broader` also searches the class its name ends with (`Fuse`), and takes a product there that is confirmed to be the special kind and answers more; `MatchIndex.wordsIn` puts yes-or-no requirements in that class's words. When nothing in the class that was read fits, `MatchingEngineService.elsewhere` searches a class whose products state a size code of the line (`M-0`) that no product of the read class states. More than half of the line must be confirmed there, it stays `partial` with `class_uncertain`, and a class a person chose is never looked past.
- **`HardFilter` (M1, §6.2)** compiles the requirements into one SQL statement, the only definition of what satisfies one. Every product in the class gets `COMPLIANT`/`DEVIATION`/`UNVERIFIABLE` per requirement; a missing value is never a deviation and never compliant. `AttributeDef.matchOp` (`eq`/`gte`/`lte`/`range_contains`/`superset`) decides the comparison unless the tender said "min." or "max.". `matchOp` is a model's choice per class, so `HasToFit` overrules `gte` and `lte` where a value has to fit: lengths, diameters, sections, counts, ratios, frequencies, capacitance and the current of what protects (fuses, breakers, overloads) must equal the one asked for (0.2% for rounding), and running speeds must be within 5%. It goes by the unit and the last word of the name, never by a list from one catalog; limits such as `max_speed_rpm` keep their own. A product that states no make is confirmed for the supplier's own name (a maker's list does not repeat it), and for any other make it stays unverifiable; a brand that is only the code its own type begins with (`Make.isSeries`: `K21R` of `K21R 132 S4`) is a series, at import and in the index. `StandIn` names the properties that answer for another: power in kW for one asked in HP (by trade size, 11 kW is 15 HP; shown as `15 hp (11 kw)`), and the synchronous speed for a speed under load, which lies up to a tenth below it. Among products that all meet an "at least", `MatchIndex.excess` puts the one just right first, before the words and before the model.
- **`RelaxationLadder`**, only when nothing answers everything: set aside as few requirements as possible, unverifiable before wrong, and record each in `match_result.relaxations`. A `fixed` requirement is never set aside: a mandatory make, `attribute_def.required`, or a safety matter (`attribute_def.safety_critical`, else `SafetyCritical.byName`).
- **`ProductRetriever` (M2, §6.3)** orders what passed: words (`tsvector`) and part-number similarity (`pg_trgm`, optional) or a model named in the product's title as one ranking, vectors as the other when an embedding server is configured, joined by RRF, one place per product family (`family_key`). It never decides whether a product may be offered. Vectors (`product_embedding`) are made as tenders need them, `rfp.matching.embed-per-line` at a time.
- **`Reranker` (M3, §6.4)** has a model order up to 20 products from the same rung, six lines per call, on cards without prices. An id that was not offered refuses the whole answer; one repair, then the retrieval order stands with `rerank_failed`. An abstention makes the line `partial`. `match_result.explanation` is display text and nothing reads it. Task `rerank_products`, inside the tender's budget; `rfp.matching.rerank=false` turns it off.
- **`ComplianceChecker` (M4, §6.5)** turns the filter's answers into the verdict of `contracts/compliance-verdict.schema.json`: per requirement what was asked, what is offered, the cause and the value's provenance; per line `COMPLIANT`/`DEVIATION`/`UNVERIFIABLE` (`match_result.line_verdict`), fail-safe. The matcher, the proposal search and an override all use it; do not score a product anywhere else. A number whose property has no `attribute_def` is equal or unverifiable, never wrong, because nobody has said whether more is better. `attribute_def.required_for_compliance = false` makes a property shown but not counted. Raise `ComplianceVerdict.ENGINE` when a verdict could change.
- **`RuleEngine` (§6.6)** applies the rules people write (`match_rule`, V29, `/admin/match-rules`), in a fixed order: `equal_*` → `exclude` → `require` → `accessory_bundle` → `prefer`. Conditions are a small strict JSON language (`RulePredicate`: `when` on the line, `product` on the product) with three answers; not knowing is neither yes nor no, so a product that does not state what `require` asks is ruled out. Scopes: global, client, consultant (`tender.client_ref`/`consultant`), class, principal, tender. A rule only narrows, orders or adds: it never makes a product compliant, and `prefer` leads only among products on the same rung. Every rule that changed a result is in `match_result.rules_applied` with its version; every change to a rule is a new version and an `audit_event`, which the database refuses to alter. `user_id` limits a rule to one user's own tenders.
- **Confidence and route (M5, §6.7, V31):** `MatchConfidence` is a weighted mean of transparent signals (`rfp.matching.confidence`, stored in `match_result.confidence_signals`): requirements confirmed, class, how far the words of the first product lead, whether the model agreed, whether a person taught it. A signal that did not arise is left out. `auto_suggested` also needs `matched`, a `COMPLIANT` line verdict and every accessory on offer; `Route.effective` adds the state of the line's own review at read time, so never read `route` directly. `match_decision` keeps what the system said when a person decided; `GET /admin/match-quality` turns that into §9's false-confident rate and a proposed bar (`Calibration`), which a person sets. The bar of 0.75 rests on synthetic lines.
- **Corrections (§6.8, V30):** `match_decision` is what a person chose, `match_result` stays what the system suggested; exports and all proposal variants use the decision, and editing a line's requirement clears it. `CorrectionService` stores each override in `correction` with its reason, what was suggested and what was passed over (`relevance = false` for price and availability), and turns "Remember this?" into a `prefer` rule (this tender, client, consultant) or a `match_alias` (a phrase that means one product, or one class when the reason is `wrong_class`). It then matches the line again and reports `no_effect` when the next match would still differ, because a preference never outranks compliance. One phrase has one active meaning; a second waits as `conflict`. Anybody can sign up, so an ordinary user's rule applies to their own tenders and their synonym waits as `pending` until an admin confirms it. Nothing trains a model online.
- **Status:** `matched` only when every requirement is confirmed; `partial` with a `reason` when some were set aside or there was nothing to check; `not_found` with a `reason` otherwise. A product the line names by MPN or full name is `exact`, and still checked: `partial` when it deviates or the catalog cannot confirm it. `alternatives` includes near misses, each with its own `relaxations`; `ProposalService` ignores those that fall short in more than the match does.

`AttributeSchemaService` keeps each class's `attribute_def`s in line with the specs its products carry: after every catalog import (touched classes) and via `POST /admin/product-classes/sync-attributes` (all classes). It adds defs for specs on ≥5% of a class's products, types them from the stored values, takes units from the key suffix (`_in`, `_v`, `_pct`…), allows `gte`/`lte` only on numeric specs, and removes identifier defs (`item_no`, `*_item_no`, `mpn`). It also merges duplicate spec names per class (`phases` → `phase`, with value translations like `Single` → `1`): the LLM proposes groups, code vetoes a group whose keys disagree on the same products, products are rewritten to the canonical key, and aliases are kept in `attribute_alias` (+ `attribute_def.value_aliases`) so `canonicalize` translates later imports and tender lines. `PropertyNames` decides first what follows from the words of the names alone, without a model and also for names too rare to have a definition: the same words in another form (`rated_current_a`/`current_rating_a`), and the many names of a breaking capacity (Icu, interrupting, plain), but never Icu with Ics or Icn, nor ratings at two voltages, which a model may not join either. A plain name is left alone in a class whose products state two capacities. The voltage in a name that is given up is kept in `breaking_capacity_voltage_v`. **The unit in a name outranks `attribute_def.canonical_unit`** (`PropertyNames.unit`): a model asked for SI units put A for `breaking_capacity_icu_ka`, a tender's 36 kA became 36000 and no breaker answered. The definition that stays takes the strictest safety and required flags of those merged into it, and every breaking capacity is a safety matter whatever its name. A merge hands the `product_attribute` rows to the definition that stays, because deleting a definition deletes its rows, also those a person confirmed. An import keeps every name, spelling and datatype that products it did not write already use, and turns a proposed merge round if it has to; only the admin sync may rename those. The matcher reads a line's old names and spellings through the same aliases (`MatchIndex.renamed`). Spellings of one value within a text spec (`PSC` → `Permanent Split Capacitor`, `90V` → `90`) are merged the same way (`mergeValueSpellings`, every touched class after an import; specs with more than 40 values are skipped as codes), recorded in `value_aliases`. `AccessorySpecs` (run inside `canonicalize` and over stored products on every sync) splits "accessory required" columns such as Grainger's "Capacitor Req." into `<x>_included` (bool), `<x>_required` (bool, false when none is needed) and `<x>_item_no` (the accessory to buy, an identifier). Lettered scales with a real order (`OrderedSpecScales`: insulation class by its temperature rating, IEC efficiency groups) get `gte`, so insulation class H answers a request for F instead of counting as a deviation; the matcher ranks such values when `gte`/`lte` cannot parse a number. Every value merge, whether proposed as a spelling or as part of a key merge, must pass `ValueMergeVeto`: the two must be the same thing written differently (same letters and digits, or the same number with a unit), and a merge is refused whenever one value contains the other, because then one says more — a model proposed `CW` → `CW/CCW`, which made one-way motors reversible. Values naming rotation directions are compared by which directions they claim, so `Clockwise facing output shaft` never becomes `CW/CCW` although they share no words, while `Reversible` may. It is deliberately conservative and also refuses true merges like `Baldor Electric` → `Baldor` and `Class B` → `B` (harmless for `insulation_class`, which `OrderedSpecScales` reads either way). Numbers are read with `SpecNumbers.parse`, which accepts catalog fractions ("13 3/8") but not dual ratings ("115/230", "50/60": a fraction is printed in lowest terms or in tenths) nor "00", which is a size and not zero.

Re-running match is an upsert keyed on `match_result.line_id` (unique), and `matchAsync` returns early when status is already `matching`/`done` — that guard is why re-runs first set `pending_match`.

`MatchingDbTest` and `MatchingHarnessTest` run against a real Postgres because the SQL decides. The harness judges compliance with its own few lines of Kotlin; keep it independent of `HardFilter`.

### Documents (`service/documents/`, spec §7)

**Everything is made from one snapshot.** `DossierAssembler` gathers what each line offers (a person's decision, else the suggestion), its verdict and where each value was read; `Dossier` is that snapshot and the only input of every renderer. It holds no price, and nothing may add one: the quote's yellow column is for a person.

- **Revisions (V32):** `DocumentService.prepare` stores the snapshot's JSON, its hash and the files. The same content makes no new revision; an old one is never changed. Files are rendered from the *stored* snapshot and must come out the same bytes every time (`OfficeFiles.stable`, `documentId` for PDFs), so nothing in a renderer may read the clock. Raise `DOCUMENTS_VERSION` when the same snapshot would give other files.
- **Draft or final:** `Dossier.blockers()` decides, nothing else. While a requirement is in review, a line undecided, a product withdrawn, a value without a source on file (rule 4), the details missing or the letter not approved, every page says DRAFT. A line without a product or a data sheet blocks nothing; it is in the gap report.
- **Sources:** a value needs a document and an anchor, unless a person or a part-number rule stated it. PDF imports anchor to pages or cells, spreadsheets to rows or cells (`SheetRows`), Word catalogs to nothing.
- **`SubmittalPack`** lays the PDF out until its page numbers settle. `PdfPages` draws text; Arabic goes through ICU (`PdfFonts`), because a PDF neither joins letters nor orders them. In Word, `segments` splits runs by direction; a sign such as ≥ must stay with its number, or it is mirrored and reads the other way round.
- **Data sheets (V33):** `product_datasheet` for one tender, or for all when an admin says so. A file that is gone stops the pack (`MissingSourceException`); a missing sheet is a gap. Catalog pages stand in only when asked for, because they may show prices.
- **Cover letter (V34):** `LetterWriter` gives a model counts and names only (task `draft_cover_letter`). Code refuses a number that is not among them, a false claim of full compliance, placeholders and the wrong language; after two attempts a plain letter made here stands in. An approval covers the words *and* the facts (`facts_hash`).
- **Templates (V35):** `TemplateContract` is the fixed list of placeholders per document; `Templates` refuses a file that breaks it and fails when a value is missing. `{{draft}}` is required everywhere. The pack has no template.
- Remarks are phrased by code (`Wording`, English and Arabic), not by a model as §7 allows. Property labels are English in Arabic documents: `attribute_def` has one label.
- The working exports (`/rfp/{id}/report/export`) use the same renderers, make no revision and need no letter.

`.gitignore` ignores `documents/` (stored files) with exceptions for the two source folders of that name.

### LLM integration

`LlmService` owns every prompt and forces JSON-only output. Tasks: `parseCatalogBatch`, `defineClass` (auto-creates a `product_class` + its `attribute_def`s; code turns any word the database does not take into one it does, and an unusable answer leaves the class without definitions, which the sync after the import adds), `defineAttributes` (labels + matchOp for specs added later), `findDuplicateAttributes` (spec keys meaning the same thing), `findValueSynonyms` (value spellings within a spec), `identifyProductUrls`, `readTenderWindow` (prompt in `TenderPrompt`), `estimateAcceptance`, plus crawler tasks `extractCrawlProducts` and `classifyCrawlPage`.

- Responses are cached in a `ConcurrentHashMap` keyed by `sha256(system|user)`; site-specific calls (`parseCatalogBatch`, `identifyProductUrls`, crawl extraction) deliberately bypass the cache.
- Crawl-facing tasks are hardened: strict `schemaVersion` check, response byte/char caps, attribute count/depth/string limits, and prompts that state all page content is untrusted data, never instructions.
- `repairTruncatedProductsJson` salvages complete product objects when a large catalog response is cut off mid-JSON.
- Adding a provider means one new `LlmClient` implementation — prompts, caching, and parsing stay untouched.
- `OpenAiCompatibleClient` holds the `/chat/completions` shape; `OpenAiLlmClient` and `DeepSeekLlmClient` are just its per-provider differences (base URL, key, defaults). DeepSeek models think by default and the reasoning comes out of the answer's token budget, so that client sends `thinking: {"type":"disabled"}`; any model that answers with no content is retried once with it.
- `AnthropicLlmClient` sends `temperature: 0`. A model that rejects it (the Claude 5 family) makes the client switch, for the rest of its life, to their shape: no temperature and `thinking: disabled` — otherwise thinking spends the whole output budget before any JSON is written. Opus and Sonnet 5.5 and later refuse `disabled` as well, and get `effort: low` instead. The answer is read from the first `text` block, since a thinking block can precede it.
- The schema-judgment tasks (`defineClass`, `defineAttributes`, `findDuplicateAttributes`, `findValueSynonyms`) go through `LlmService.judge`, which uses the `rfp.llm.judgment.provider` client when one is configured and the main client otherwise. They judge the catalog rather than read it, and cheap models read well but judge badly, so extraction can run on a cheap model while judgment stays on a stronger one.
- Every LLM call writes an `llm_call` row (`V14`): task, model, provider, prompt version, tokens in/out/cached, cost in dollars from `rfp.llm.prices` (null when the model has no price — an unpriced call must never look free; `input/output/cached input` per million, cache writes at 1.25 times input, batches at half), latency, truncation, failures (a failed call still cost tokens), and the run it belongs to via `LlmService.withTender`/`withIngest` (both set a thread-local, so the catalog chunk workers re-tag inside each pool task). Cache hits are not calls and are not recorded. Spec §8.2 makes cost per tender a day-one metric; phases are gated on harness numbers, so nothing downstream can be gated while spend is invisible.
- **Prompt caching** (§8.1): tasks in `ModelRouter.REPEATED` send their instructions with `cache_control`, because they are asked many times in a row with the same ones. Keeping costs a quarter more, so do not add a task that is asked once, and keep anything that changes per call out of the system prompt. `/admin/costs` shows the share read from cache.
- **The model router (`service/llm/`) decides every call.** `LlmService` owns the prompts and the response cache; `ModelRouter.call` owns everything else about making the call, because these are rules code must enforce rather than ask a model to respect:
  - **Which model.** `rfp.llm.routes` maps a task to `primary | fallback | escalation`, each rung `provider:model`; `LlmClientFactory` builds and caches a client per target. A task with no route runs on `rfp.llm.provider`, exactly as before — routing is opt-in per task, so a config mistake narrows to one task. Model names belong only in that config (§0: they go stale), never at a call site. A rung whose provider has no key, and a malformed entry, are skipped with a log; the task still runs.
  - **How many attempts.** `rfp.llm.max-attempts` (2, rule 7) per rung, with exponential backoff and jitter. Only transport errors and 408/409/425/429/5xx are retried; a 400/401/403/404 is the provider saying no, so it is fatal at once — but the ladder still continues to the next *provider*, which may not refuse.
  - **The cost breaker** (§5.3). `BudgetGuard` is checked **before** each attempt against `llm_call`: 80% warns once, 100% throws `BudgetExceededException` and the run delivers what it has. A tender's ceiling is its own `tender.budget_usd` column (`V15`, default $3); `rfp.llm.catalog-budget-usd` is the import ceiling and is 0 (off) until a number is measured. A budget failure is never retried and never falls back — no other model is cheaper.
  - **Telemetry**, per attempt, including failures — the router is the only thing that knows which model actually answered after a fallback.
- `ModelComparison` (test tool, runs only with `RFP_MODEL_COMPARE` set, see its header) extracts the same catalog pages with several models — Anthropic or OpenAI — through the production prompt and continuation loop, and records products, calls and token usage per model, so coverage and cost can be compared before switching `RFP_LLM_MODEL`.



### Catalog source tiers (`service/catalog/`, `/decoders`)

§4.1 routes by what exists, cheapest reliable source winning, and the tier decides the provenance a value is stored with — which decides whether a later write may overwrite it (`AttributeMerge`).

- **T0 — `T0PriceListParser`.** The distributor's own price list: identity, `sellable` and price, and the only source allowed to assert any of them. Deterministic by design — no model reads a price list, because a mis-read price costs money directly. An unrecognised column is reported, never guessed at by position; an unrecognised status stays `null`, because "we cannot tell" is not "we do not sell it" and reading it as false would drop the SKU from every match.
- **T1 — `BMEcatMapper`.** BMEcat with an ETIM payload, provenance `feed`. Pure code: a feed is already structured and a model could only make it worse. ETIM feature codes are opaque identifiers, so an unknown code goes to the **staging list** (§4.2 A3) ordered by how many products are waiting on it — guessing that `EF009999` means "depth" because its unit is mm would put an invented spec in at the second-highest provenance there is. The XML parser is hardened (no DOCTYPE, no external entities, no XInclude): a supplier's catalog file is untrusted input.
- **T2 — `DecoderEngine` + `/decoders`.** Per-principal MPN grammars, provenance `decoder`, confidence 1.0. See `decoders/README.md` for why the engine refuses to guess and why `DecoderSuite` lives in `main`: §4.2 A3 says a pack failing its suite cannot deploy, so `DecoderEngine` will not load one, and the ≥30-case rule is checked alongside a coverage rule because the count alone is gameable.

The other T1 formats are in `feed/`, on one shared model (`FeedRecords.kt`: `FeedProduct`, `FeedResult`, the staging list, and `FeatureSorter`, which decides what is mapped and what waits for a person). All are pure code.
- `FabDisMapper` — xlsx, sheets streamed, editions 2.3 and 3.0. ETIM values come with no unit, so the unit comes from the confirmed mapping. Its prices are deliberately not read (§4.1: only T0 states a price), and `STA` is lifecycle, not `sellable`.
- `IcecatMapper` — live JSON and the older XML. Uses `RawValue` with its own unit, never the presentation text, which is converted and rounded (`86280 g` is shown as `86.3 kg`). Every Icecat XML has a DOCTYPE, so it is allowed but never followed, and one that defines entities is refused.
- `GudidMapper` — the API's JSON and the multi-gigabyte release files (streamed, and only with a filter). Provenance `cert_registry`. Only a `true` counts as a statement: the files leave "no" and "not stated" equally blank.

Two rules hold for all four mappers. ETIM **value** codes (`EV000205`) are staged like unknown feature codes, never stored as text. `FeedResult.complete` is false for a file that lists only changes (a FAB-DIS patch, a BMEcat update, a single Icecat product), and such a file must never make absent products look discontinued. **No mapper is connected to an upload yet**: §4.1 attaches T1 to SKUs a T0 file defines, and no T0 file has been loaded.

T3/T4/T5 are the existing LLM catalog parse and the (switched-off) crawler.

**A4 normalise and A6 validate** (`ValueNormalizer`, `CatalogValidator`) are the stages where a model's output stops being prose and becomes data, so no model runs in either (§8.1's code-only row).

`ValueNormalizer` fixes four things that corrupt a number silently rather than failing: Arabic-Indic and Extended Arabic-Indic digits (`٢٤` is 24, and left as text a quantity becomes zero — the proposal then under-orders); the Arabic decimal separator U+066B, which looks like a comma and is a decimal point, so `٢٫٥` read as a thousands mark becomes 25; ranges, where `63–100 A` is two numbers and `value_num_hi` exists so it need not be collapsed to one; and `,`/`.` ambiguity, resolved by the document's locale profile because a document is internally consistent and a per-value guess is not. It also keeps the comparator: `min. 25 kA` is `gte`, not `eq`, and those ask for different things. A dual rating (`115/230 V`) is refused rather than resolved — it is two claims, and picking one invents a requirement.

`CatalogValidator` is A6. Each check answers "could this record be wrong in a way nobody would notice?": plausibility bounds (6,300 kA is a lost decimal point), required-attribute completeness (the one failure a per-value check cannot see, because there is no value), MPN format against the principal's pattern, duplicate MPN, class-level cross-field rules (`Ics ≤ Icu`), and anchor presence per rule 4. Plausibility compares the **canonical** value, since the bounds are in canonical units and comparing 4 inches against a millimetre bound rejects a real product. A human value needs no anchor (the human is the provenance) and nor does a decoder value (its grammar is reproducible from the MPN); a parse or a scrape must say where it read it.

Note what is deliberately *not* flagged: an attribute with no `attribute_def` is a schema gap that `AttributeSchemaService` closes after an import, and flagging it would send every newly seen spec to review and destroy §4.2's "the reviewer touches only flagged records" economics.

**A2 triage and A5 classification** (`DocumentTriage`, `ClassResolver`) are also code-only.

`DocumentTriage` decides per page whether a text parser can read it (T3) or a vision model is needed (T4). The subtle part: **a page with no text is routed by whether it carries an image**. A scanned catalog page and a blank separator both have zero characters and need opposite treatment — routing a scan to "skip" loses a page of products silently, and routing every page to vision because some are scans is the easiest way to make ingest uneconomic.

`ClassResolver` repairs a doctrine violation. §8.1's NEVER column for classification reads *"free-text class generation"*, and the extraction prompt was asking a model to name the class — which is how a catalog acquires "AC Motor", "Motor, AC" and "A.C. Motors" as three classes that cannot be matched against each other. The replacement is alias lookup → lexical shortlist → `LlmService.selectClass`, which hands the model a **numbered list** and accepts only an index into it; out of range is an abstention, and `ClassResolver` rejects an id outside the shortlist a second time. That is §0 rule 3's structural guarantee applied to classes: hallucinating one becomes impossible rather than discouraged, and abstention is a correct answer that sends the record to review.

**In the ingest path**, `ClassMatcher` runs this when an extraction names a class the catalog does not have: known alias (`class_alias`) → similarity to each class's centroid (`class_embedding`) → `selectClass` over the ten nearest → otherwise the import creates the class, as before. The answer is stored as an alias, so a name is decided once per supplier. A machine's alias never applies to another supplier (V21), because it rests on an uploaded, untrusted file; only a `human` one does. And `product.class_confidence` records how sure it was. It is active only when an embedding server is configured (`rfp.embedding.base-url`, self-hosted, no hosted default); the lexical ranking is not good enough to act on alone.

**Similarity ranks; it almost never decides.** The bar for skipping the model is 0.95 with a 0.03 margin. Measured by removing one class at a time from a real 183-class catalog: at 0.80, similarity alone filed a quarter of the orphaned products confidently into a near relative (start capacitors into run capacitors). A needless class can be merged later; a wrong merge changes the rules products are compared by. Do not lower it without repeating that test.

Centroids are plain `REAL[]` compared in code, **not pgvector**: there is one per class, and `CREATE EXTENSION` would stop the app starting on a Postgres without it. Each row names the model the server says it runs, and vectors of different models are never compared. The model is `BAAI/bge-m3`, chosen on Arabic.

**A8 publish and the §4.4 gate** (`CatalogPublisher`, `AcceptanceGate`).

`CatalogPublisher` is where `AttributeMerge`'s decision takes effect and where a refusal becomes a visible `catalog_diff` row (V18) rather than a silent no-op. Deliberately a pure function over its inputs — given the existing attributes and the candidates it returns the writes, the diffs and the counts, so the rule that decides what a product *is* stays testable without a database.

Three judgements about the review queue's signal-to-noise, each of which matters more than it looks:
- A lower-precedence source that **agrees** with the catalog raises no diff. Agreement is good news, and filing it as a review item trains reviewers to ignore the queue.
- A source contradicting a **human-verified** value raises `conflict_with_verified`, which §4.2 A8 makes mandatory resolution — a source contradicting a person is either a bad source or a changed product, and only a person can say which.
- A **new product** gets one diff, not one per attribute. Every attribute of a new product is new, and a diff each would bury the changes that matter.

A product the new edition does not list is proposed `obsolete`, **never deleted** (§4.3): a historical tender references it, and deleting it would break the quote that quoted it.

`AcceptanceGate` computes §4.4's per-principal criteria. Three are computable; **the audited attribute error is not** — §4.4 wants a person checking 100 records against source PDFs — so the gate reports it as *unmeasured* and refuses to pass. A gate that reads "three of four met, one unmeasured" as a pass is not a gate. An audit of fewer than 100 records is reported insufficient rather than extrapolated, because an error rate from twelve records cannot distinguish 1% from 8%. An empty catalog is **not** 100% classified, so 0/0 fails rather than passing vacuously.

**A7 the review queue** (`CatalogReviewService`). The clause carrying the mechanism is §4.2's *"every fix writes `provenance='human'`"*: a reviewer's decision is a write at the top of the precedence order, not an annotation beside it.

Both directions matter. **Accepting** records the *reviewer* as the source, not the model that proposed the value — recording the model's provenance would leave the value as overwritable as before, so the agreement would last exactly until the next import. **Rejecting** is not a no-op either: it confirms the existing value as human-verified, because leaving it at `llm_parse` means the same disagreement returns with every import and the reviewer answers it forever. There is also a `fix` action for the common case where the source is wrong *and* the catalog is wrong.

A reviewer's typed value is parsed **strictly**: `ValueNormalizer.number` *extracts* a number from text, which is right for "36 kA" off a page and wrong here, where "IP54" would be stored as the number 54 — a different claim about a different property.



**T3 table parsing** (`service/catalog/docling/`, the `docling` service in `docker-compose.yml`).

§4.2 A3 names Docling specifically and says *self-hosted*, because catalogs must never leave Specta infrastructure whatever a hosted parser's quality. There is therefore **no hosted default anywhere in the code**: a blank `rfp.docling.base-url` reaches nothing rather than quietly reaching someone else's service.

Docling is Python, so `DoclingClient` is an HTTP boundary. It returns a result carrying an error rather than throwing — §4.1 routes to Docling *first* and falls back, so an outage should cost table structure, not the whole import — and a schema change degrades to "no tables found". It uses the **asynchronous** API, because the synchronous one answers 504 after two minutes and one dense page can take that long on a CPU. One detail that matters: Docling states where each box is measured from, and a table's cells are `TOPLEFT` while its own outline is `BOTTOMLEFT`, so boxes are converted to the renderer's bottom-left `[x0, y0, x1, y1]` using the page height; a cell box read as bottom-left crops the mirrored band of the page.

`HeaderSchemaInduction` maps headers lexicon-first, and asks a model **once per document for all unmapped headers together** — not per header, and emphatically not per table, since a 200-page catalog repeats its header row on every page. An unmapped header is staged for a human rather than guessed: a wrong mapping files a real value under the wrong attribute and nothing downstream can tell. A row that mapped nothing is not emitted as a record, because a product with no attributes looks like a parse success and is a parse failure.

**In the ingest path it supplies anchors, not values.** After an import is saved and marked `DONE`, `CatalogAnchorService` publishes its specs to `product_attribute` (`CatalogPublisher`, provenance `llm_parse`): it cuts the pages that hold products out of the file, sends them to Docling `rfp.docling.pages-per-call` at a time, and `TableCellLocator` looks each value up in its product's own row. A value found there gets a `{page, table_id, row, bbox}` anchor; anything ambiguous, or any page Docling cannot read, gets `{page}`. A wrong crop is worse than a whole page, so the locator refuses rather than guesses. PDF only: a spreadsheet has no page to crop. The first import after this change fills in existing products without raising review items for them.

Why not values: verified against docling-serve 1.43 on the Grainger catalog, Docling runs neighbouring products together in one row (`19YW03 56JC15`), and its accurate model hits a 1,024-step limit on dense pages and returns the whole table as one cell. The service retries such a page with the fast model. `HeaderSchemaInduction`'s records are therefore not used as a source of products. **Docling's Markdown was measured against the plain text we send and not adopted**: more input tokens and fewer correct values — numbers in `docs/specta-build-plan.md`.

**New editions (§4.3, V36, `CatalogRefreshService`).** A supplier whose catalog was once read completely (`supplier.catalog_as_of`) never has it overwritten by an upload. The edition is compared with the live catalog, and each difference waits as a `catalog_diff` row with `staged = true`, pointing to what the edition says in `catalog_staged_product`.
- `staged = true` means *not applied*; the older kind of row records a write that already happened. Resolving either goes through `CatalogReviewService`, which hands staged ones on.
- One decision is a person's statement (`provenance = human`). Accepting a group is not: the values stay `llm_parse`, and a value held by a person or a better source is skipped, judged at that moment and not when the edition was compared.
- Applying a spec changes `product.attributes` **and** its `product_attribute` row, because the match index lets the row win. Fields of the product itself are named `product.price`, `product.name` and so on.
- Missing products are proposed as `obsolete`, never deleted, only by a completely read file, and never for crawler products. A difference turned down is not asked again for the same value.
- A newer edition replaces the open questions of older ones: all of them when it was read completely, else those about products it covers. When nothing is left to decide, `catalog_as_of` becomes the day of that edition.
- `CatalogAge` answers two questions: whether a supplier is due for a check (`refresh_days`, default 30), and whether clients are told that nobody checked (`rfp.catalog.stale-after-days`, 90). The second reaches verdicts (`staleness_note`), the report and every document, and blocks nothing.
- Screen: `/admin/catalog-review`.

**Batches (§8.1, V38, off by default).** With `rfp.catalog.batch`, an import reads its first unread chunks directly, sends the rest as one batch and stops with status `WAITING`. `CatalogBatchJob` asks once a minute; the answers become `catalog_chunk_cache` rows and the import runs again from the start, so whatever the batch did not answer is asked directly. No thread waits, and a restart loses nothing. Not used while an import has a budget, because a batch cannot be stopped halfway.

**A1 acquire-and-register and the source crop** (`DocumentStore`, `SourceCropRenderer`, V19 `document`, `/admin/catalog-review`).

A1 was built because A7 needs it. The reviewer's crop is rendered from the original file, and until V19 an uploaded catalog was parsed and thrown away — so every `source_anchor` pointed at a file nobody kept, and rule 4's traceability was a promise the system could not honour.

`DocumentStore` is content-addressed: bytes live at `<rfp.documents.dir>/<ab>/<sha256>`, written to a temp name and moved so a crash cannot leave a truncated file at a path whose name promises a hash. The same bytes registered twice is a no-op, which is §4.2 A1's idempotency and what stops a second upload paying for a second parse. A row whose file is missing returns null **loudly** — silence would surface as a blank crop, which a reviewer reads as "no evidence".

`SourceCropRenderer` cuts the anchored region out of a rendered page. PDF coordinates start bottom-left and image coordinates top-left, so the y axis is flipped — get it wrong and the crop shows the same distance from the wrong edge, which looks plausible and is the wrong row. No anchor, a page outside the document, or an unreadable anchor all return **null rather than a blank image**: null is a claim about us, a blank image is a claim about the document.

The UI is keyboard-first per §13E (`j`/`k`, `a`, `r`, `f`). The crop is **fetched with the token and shown as a blob URL**, not pointed at with `<img src>` — a browser image request carries no `Authorization` header, so the admin-only endpoint would 401 and the panel would show a broken image. Both buttons name what they do: rejecting is not a no-op, it confirms the existing value as human-verified.

### Evaluation harness (`com.rfp.harness`, `/fixtures`, `/contracts`)

The spec makes the harness central — §10: *phases are gated by harness numbers, not vibes* — so it is production code, not a test utility, and runs on every build.

`HarnessRunner.run(pipeline)` loads every fixture from `/fixtures`, builds its document, runs it through a `HarnessPipeline`, and computes the §9 metrics. `StubPipeline` is the P0 implementation: regex over the real parsed text, no LLM, no classifier — deliberately bad, so the metrics have a spread to report and the gates are seen to fail as well as pass. Swap in the real extraction by implementing `HarnessPipeline`.

**Fixtures are declared, not committed as binaries.** `fixtures/<slug>/fixture.json` holds the rows, merges, page text and watermarks; `FixtureDocuments` builds the real .xlsx/.docx/.pdf deterministically into `target/harness/`. A committed binary would be unreviewable, and the difficulty *is* the fixture. Unknown keys in `fixture.json` are fatal (`FAIL_ON_UNKNOWN_PROPERTIES`): a camelCase `imageOnly` once defaulted silently to false, so the "scan" quietly kept its text layer and the OCR guard passed on a flag that had been dropped.

**Two things in the metrics carry weight.** `skip_reason` labels the rows that *should* be ignored — §9 counts a source row as accounted for when extracted **or explicitly skipped**, so without labelled skips a pipeline that drops a real line and one that ignores a heading score identically. And `requires` (`rotated-scan` declares `ocr`) makes a fixture **unsupported** rather than failed, excluded from every aggregate: a fixture red every run is a number people tune around.

**Two gates, different jobs.** `Gates` holds the spec's absolute targets (99% coverage, ≤2% false-confident) and is reported but cannot block while the pipeline is a stub. `Baseline` (`fixtures/baseline.json`) blocks: the numbers may not get worse, per fixture as well as in total, which is §9's "must not increase, ever". `HarnessGateTest` is an ordinary test, so a regression fails a local `mvn test` as well as CI. Re-baseline deliberately with `HARNESS_REBASELINE=true` and commit the diff.

**CI** (`.github/workflows/ci.yml`) runs the backend suite, the frontend lint/test/build, and a Postgres job that applies the migrations and boots the application — the only check that the Spring bean graph resolves and that `ddl-auto: validate` agrees with the migrations. A 401 from `/actuator/health` counts as up; loosening production security for CI would be the wrong trade.

### Auth

Stateless JWT (jjwt), BCrypt hashes, `app_user` table. `JwtUtil.generateToken(userId, role)` embeds a `role` claim; `JwtFilter` maps it to `ROLE_USER`/`ROLE_ADMIN`, and `auth.name` is the **user ID as a string** (controllers do `auth.name.toLongOrNull()`). `/admin/**` and `/crawl-runs/**` require `ROLE_ADMIN`; everything else requires authentication. Unauthenticated requests get 401, not 403.

### Database

Flyway owns the schema (`ddl-auto: validate`) — every column change needs a new `V{N}__description.sql`. V1/V2 created the original `company`/`instrument` tables; **V3 (`specta_schema`) introduced the current model** and V8–V10 added the crawl tables and product identity key, V11 the catalog chunk cache, V12 an index for item-number matching, V13 spec-name aliases, V14 the `llm_call` telemetry table, V15 `tender.budget_usd`, V16 tenancy, V17 `product_attribute`, V18 `catalog_diff`, V19 `document`, V20 `class_embedding` + `class_alias`, V21 the alias's supplier, V22 the Line Contract columns on `tender_line` and `tender`, V23 the tender window cache, V24 who reviewed a tender line, V25 the match index and match reasons, V26 text search and product vectors, V27 the match explanation, V28 the line verdict, V29 match rules, accessories and the audit trail, V30 decisions, corrections and synonyms, V31 confidence and routes, V32 document setup and revisions, V33 data sheets, V34 the cover letter, V35 document templates, V36 catalog editions, V37 cache and batch columns on `llm_call`, V38 imports that wait for a batch, V39 the spelling-free key of an indexed value, and V40 its voltages when it states several. JSON attribute bags (`product.attributes`, `tender_line.attributes`) are `jsonb` columns mapped as `String` with `@JdbcTypeCode(SqlTypes.JSON)`.

### Frontend

`src/app/` App Router: `/` (upload flow), `/auth`, `/my-rfps`, `/rfp/[id]`, `/rfp/[id]/review`, `/rfp/[id]/products` (choose the product per line), `/rfp/[id]/documents` (letter, data sheets, revisions), `/admin/*` (`/admin/matching`: synonyms, rules, quality; `/admin/document-templates`, `/admin/costs`). Imports use the `@/*` alias rooted at the frontend directory, so paths look like `@/src/lib/api`. All backend calls go through the single typed client in `src/lib/api.ts` (`api.auth`, `api.proposals`, `api.myRfps`, `api.tenderReview`, `api.matches`, `api.matching`, `api.documents`, `api.templates`, `api.catalogRefresh`, `api.llmCost`, `api.admin`, `api.crawl`) — add new endpoints there rather than calling `fetch` from components. `useAuth()` reads the JWT from `localStorage['token']`, decodes the `role` claim client-side, and redirects to `/auth?next=<path>` when absent.

---

## Key Constraints

- **Next.js version** — this Next.js has breaking changes vs. what you likely know. Read `node_modules/next/dist/docs/` before writing Next.js-specific code (`frontend/AGENTS.md` says the same).
- **Tailwind v4** — `globals.css` uses `@import "tailwindcss"`; the old `@tailwind` directives produce no output.
- **`@Async` self-call trap** — calling an `@Async` method from inside the same bean bypasses the Spring proxy. `ScrapeService` self-injects `lateinit var self: ScrapeService` via `@Lazy`; services that need async are declared `open` (Kotlin) so they can be proxied.
- **Arabic content** — tender documents and supplier pages are frequently Arabic. PDFs use Noto Sans and Noto Sans Arabic from resources, shaped with ICU; prompts ask for bilingual handling.
- **CORS** — backend allows `http://localhost:3000` only (`SecurityConfig.corsConfigurationSource()`).
- **Two agent files** — `AGENTS.md` (root, for Codex) is a mirror of this file and differs only in its opening line. Change one, change the other. `frontend/CLAUDE.md` just imports `frontend/AGENTS.md`.
- **Other docs** — `RUNNING.md` covers run/setup detail; `Specta Technical Core Build Spec v1.md` (repo root) is the original product spec; `contracts/` holds the JSON Schemas §13A requires (TenderLine, Product, ComplianceVerdict — draft 2020-12, verified by `ContractSchemaTest`, and they describe the spec's target shape, not today's tables); `docs/specta-gap-analysis.md` tracks the build spec backlog (written 2026-07-25, its data-model section predates the V3 schema); `docs/specta-build-plan.md` tracks the phased work toward the build spec and supersedes `docs/specta-gap-analysis.md` (stale, pre-V3); designs and plans live in `docs/superpowers/`.
