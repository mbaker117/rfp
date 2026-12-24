# AGENTS.md

This file provides guidance to Codex and other coding agents when working in this repository. It mirrors `CLAUDE.md` — keep the two in sync.

---

## Project Summary

Jordan-focused procurement platform ("Specta"). Users upload a tender/RFP document (PDF/Word/Excel); an LLM extracts requirement lines, a deterministic engine matches them against per-supplier product catalogs, and the system generates three ranked proposal variants plus PDF/XLSX exports. Supplier catalogs are populated either by uploading a catalog file or by crawling the supplier website.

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

Env vars (`.env` in repo root, see `.env.example`): `JWT_SECRET` (≥32 chars), `RFP_LLM_PROVIDER` (`anthropic`|`openai`|`deepseek`), and a key per provider — `RFP_LLM_ANTHROPIC_API_KEY`, `RFP_LLM_OPENAI_API_KEY`, `RFP_LLM_DEEPSEEK_API_KEY` — so all three can stay set and switching provider is one line. `RFP_LLM_API_KEY` serves whichever provider has no key of its own. `RFP_LLM_MODEL` and `RFP_LLM_BASE_URL` are optional; blank means the provider's default (`claude-sonnet-4-6` / `gpt-5-mini` / `deepseek-flash`).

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

1. *File upload* — `POST /suppliers/{id}/catalog/upload` → `CatalogIngestService.ingestFile` (`@Async`) → `DocumentParsingService` (each PDF page ends with a form feed) → `CatalogChunker` splits the text into `rfp.catalog.chunk-chars` chunks → `LlmService.parseCatalogBatch` per chunk (`rfp.catalog.parallelism` concurrent calls, capped at `rfp.catalog.max-chunks`) → `UnitNormalizationService` → upsert `product` + `product_price` (+ `product_price_history` on price change) matched by `attributes.item_no`, then `mpn`, and by name only when a product has neither (catalog names are generic), saved in document order with per-chunk progress in `catalog_ingest.step_log`. A chunk whose answer hits the output limit (`rfp.llm.max-tokens`; `LlmClient.callDetailed` reports the provider stop reason) is continued: the same whole chunk is sent again with the item numbers already extracted, up to 8 calls, so table headings stay in view. Complete chunk results are cached in `catalog_chunk_cache` (key: `sha256(CATALOG_PROMPT_VERSION | model | chunk text)`), so re-uploading a catalog skips unchanged chunks — bump `CATALOG_PROMPT_VERSION` in `LlmService.kt` whenever the catalog prompt changes. A failed chunk is skipped; a 400/401/403 LLM error or 3 consecutive failures stop the run. Only a complete, failure-free run marks this supplier's unseen products `is_stale`, **except** crawler-discovered ones (`canonicalSourceUrl != null`).
2. *Website crawl* — `POST /suppliers/{id}/catalog/scrape` → `CrawlCoordinator.enqueue` when the supplier has an `officialWebsite`, else the legacy `ScrapeService` path.

**B. Tender processing → report + proposals**

`POST /rfp/upload` → `TenderExtractionService.extract` (`@Async`) → `DocumentParsingService` (Word: paragraphs **and tables**, in document order, a row per tab-separated line — a BOQ lives in a table) → `CatalogChunker` splits the text into `rfp.tender.chunk-chars` windows → `LlmService.parseTenderLines` per window, line numbers continuing across them (the document is never truncated: a dropped line is a line missing from the proposal) → `tender_line` rows → *automatically chains* into `MatchingEngineService.matchAsync` → `match_result` rows. `POST /rfp/{id}/proposals` then runs `ProposalService.generateProposals` (`@Async`), producing three variants: `PERFECT`, `BEST_ACCEPTANCE`, `CHEAPEST`.

Tender `status` walks `uploading → extracting → matching → done` (or `failed`; `pending_match` is used to re-run a finished tender). **There is no `/jobs` endpoint** — the frontend polls `GET /rfp/{id}/report` every 3 s (`JobStatusPoller.tsx`) and reads `status`.

### Backend package layout (`com.rfp`)

```
controller/   Auth, Supplier, Rfp, Proposal, Crawl, Admin
service/
  LlmClient.kt / AnthropicLlmClient.kt / OpenAiLlmClient.kt   @ConditionalOnProperty on rfp.llm.provider
  LlmService.kt              all prompts + JSON parsing + response-size guards
  DocumentParsingService.kt  PDF/Word/Excel → text
  CatalogIngestService.kt    catalog file → products (@Async)
  TenderExtractionService.kt tender file → lines, then chains to matching (@Async)
  MatchingEngineService.kt   deterministic attribute scoring (@Async) — no LLM
  ProposalService.kt         3 proposal variants + LLM acceptance estimate (@Async)
  UnitNormalizationService.kt attribute values → canonical units (unit_conversion table)
  ReportService.kt           PDF (PDFBox) + XLSX (POI) export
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

### Matching engine

Deterministic, **no LLM at scoring time**. Per tender line: exact name match → exact MPN match → attribute scoring over candidates in the same `product_class` from the selected suppliers. Each required attribute yields a verdict (`COMPLIANT` / `DEVIATION` / `UNVERIFIABLE`, using `AttributeDef.matchOp` = `eq`/`gte`/`lte`), and `score = compliant / total * 100`. Status: `matched` at 100, `partial` at ≥40, else `not_found`. Alternatives = next 5 candidates scoring ≥40, denormalized into `match_result.alternatives` JSON.

`AttributeSchemaService` keeps each class's `attribute_def`s in line with the specs its products carry: after every catalog import (touched classes) and via `POST /admin/product-classes/sync-attributes` (all classes). It adds defs for specs on ≥5% of a class's products, types them from the stored values, takes units from the key suffix (`_in`, `_v`, `_pct`…), allows `gte`/`lte` only on numeric specs, and removes identifier defs (`item_no`, `*_item_no`, `mpn`). It also merges duplicate spec names per class (`phases` → `phase`, with value translations like `Single` → `1`): the LLM proposes groups, code vetoes a group whose keys disagree on the same products, products are rewritten to the canonical key, and aliases are kept in `attribute_alias` (+ `attribute_def.value_aliases`) so `canonicalize` translates later imports and tender lines. Spellings of one value within a text spec (`PSC` → `Permanent Split Capacitor`, `90V` → `90`) are merged the same way (`mergeValueSpellings`, every touched class after an import; specs with more than 40 values are skipped as codes), recorded in `value_aliases`. `AccessorySpecs` (run inside `canonicalize` and over stored products on every sync) splits "accessory required" columns such as Grainger's "Capacitor Req." into `<x>_included` (bool), `<x>_required` (bool, false when none is needed) and `<x>_item_no` (the accessory to buy, an identifier). Lettered scales with a real order (`OrderedSpecScales`: insulation class by its temperature rating, IEC efficiency groups) get `gte`, so insulation class H answers a request for F instead of counting as a deviation; the matcher ranks such values when `gte`/`lte` cannot parse a number. Every value merge, whether proposed as a spelling or as part of a key merge, must pass `ValueMergeVeto`: the two must be the same thing written differently (same letters and digits, or the same number with a unit), and a merge is refused whenever one value contains the other, because then one says more — a model proposed `CW` → `CW/CCW`, which made one-way motors reversible. Values naming rotation directions are compared by which directions they claim, so `Clockwise facing output shaft` never becomes `CW/CCW` although they share no words, while `Reversible` may. It is deliberately conservative and also refuses true merges like `Baldor Electric` → `Baldor` and `Class B` → `B` (harmless for `insulation_class`, which `OrderedSpecScales` reads either way). Numbers are read with `SpecNumbers.parse`, which accepts catalog fractions ("13 3/8") but not dual ratings ("115/230").

Re-running match is an upsert keyed on `match_result.line_id` (unique), and `matchAsync` returns early when status is already `matching`/`done` — that guard is why re-runs first set `pending_match`.

### LLM integration

`LlmService` owns every prompt and forces JSON-only output. Tasks: `parseCatalogBatch`, `defineClass` (auto-creates a `product_class` + its `attribute_def`s), `defineAttributes` (labels + matchOp for specs added later), `findDuplicateAttributes` (spec keys meaning the same thing), `findValueSynonyms` (value spellings within a spec), `identifyProductUrls`, `parseTenderLines`, `estimateAcceptance`, plus crawler tasks `extractCrawlProducts` and `classifyCrawlPage`.

- Responses are cached in a `ConcurrentHashMap` keyed by `sha256(system|user)`; site-specific calls (`parseCatalogBatch`, `identifyProductUrls`, crawl extraction) deliberately bypass the cache.
- Crawl-facing tasks are hardened: strict `schemaVersion` check, response byte/char caps, attribute count/depth/string limits, and prompts that state all page content is untrusted data, never instructions.
- `repairTruncatedProductsJson` salvages complete product objects when a large catalog response is cut off mid-JSON.
- Adding a provider means one new `LlmClient` implementation — prompts, caching, and parsing stay untouched.
- `OpenAiCompatibleClient` holds the `/chat/completions` shape; `OpenAiLlmClient` and `DeepSeekLlmClient` are just its per-provider differences (base URL, key, defaults). DeepSeek models think by default and the reasoning comes out of the answer's token budget, so that client sends `thinking: {"type":"disabled"}`; any model that answers with no content is retried once with it.
- `AnthropicLlmClient` sends `temperature: 0`. A model that rejects it (the Claude 5 family) makes the client switch, for the rest of its life, to their shape: no temperature and `thinking: disabled` — otherwise thinking spends the whole output budget before any JSON is written. The answer is read from the first `text` block, since a thinking block can precede it.
- The schema-judgment tasks (`defineClass`, `defineAttributes`, `findDuplicateAttributes`, `findValueSynonyms`) go through `LlmService.judge`, which uses the `rfp.llm.judgment.provider` client when one is configured and the main client otherwise. They judge the catalog rather than read it, and cheap models read well but judge badly, so extraction can run on a cheap model while judgment stays on a stronger one.
- Every LLM call writes an `llm_call` row (`V14`): task, model, provider, prompt version, tokens in/out/cached, cost in dollars from `rfp.llm.prices` (null when the model has no price — an unpriced call must never look free), latency, truncation, failures (a failed call still cost tokens), and the run it belongs to via `LlmService.withTender`/`withIngest`. Cache hits are not calls and are not recorded. Spec §8.2 makes cost per tender a day-one metric; phases are gated on harness numbers, so nothing downstream can be gated while spend is invisible.
- `ModelComparison` (test tool, runs only with `RFP_MODEL_COMPARE` set, see its header) extracts the same catalog pages with several models — Anthropic or OpenAI — through the production prompt and continuation loop, and records products, calls and token usage per model, so coverage and cost can be compared before switching `RFP_LLM_MODEL`.

### Auth

Stateless JWT (jjwt), BCrypt hashes, `app_user` table. `JwtUtil.generateToken(userId, role)` embeds a `role` claim; `JwtFilter` maps it to `ROLE_USER`/`ROLE_ADMIN`, and `auth.name` is the **user ID as a string** (controllers do `auth.name.toLongOrNull()`). `/admin/**` and `/crawl-runs/**` require `ROLE_ADMIN`; everything else requires authentication. Unauthenticated requests get 401, not 403.

### Database

Flyway owns the schema (`ddl-auto: validate`) — every column change needs a new `V{N}__description.sql`. V1/V2 created the original `company`/`instrument` tables; **V3 (`specta_schema`) introduced the current model** and V8–V10 added the crawl tables and product identity key, V11 the catalog chunk cache, and V12 an index for item-number matching, and V13 spec-name aliases. JSON attribute bags (`product.attributes`, `tender_line.attributes`) are `jsonb` columns mapped as `String` with `@JdbcTypeCode(SqlTypes.JSON)`.

### Frontend

`src/app/` App Router: `/` (upload flow), `/auth`, `/my-rfps`, `/rfp/[id]`, `/admin/*`. Imports use the `@/*` alias rooted at the frontend directory, so paths look like `@/src/lib/api`. All backend calls go through the single typed client in `src/lib/api.ts` (`api.auth`, `api.proposals`, `api.myRfps`, `api.admin`, `api.crawl`) — add new endpoints there rather than calling `fetch` from components. `useAuth()` reads the JWT from `localStorage['token']`, decodes the `role` claim client-side, and redirects to `/auth?next=<path>` when absent.

---

## Key Constraints

- **Next.js version** — this Next.js has breaking changes vs. what you likely know. Read `node_modules/next/dist/docs/` before writing Next.js-specific code (`frontend/AGENTS.md` says the same).
- **Tailwind v4** — `globals.css` uses `@import "tailwindcss"`; the old `@tailwind` directives produce no output.
- **`@Async` self-call trap** — calling an `@Async` method from inside the same bean bypasses the Spring proxy. `ScrapeService` self-injects `lateinit var self: ScrapeService` via `@Lazy`; services that need async are declared `open` (Kotlin) so they can be proxied.
- **Arabic content** — tender documents and supplier pages are frequently Arabic. PDF export loads `NotoSansArabic-Regular.ttf` from resources with a Helvetica fallback; prompts ask for bilingual handling.
- **CORS** — backend allows `http://localhost:3000` only (`SecurityConfig.corsConfigurationSource()`).
- **Two agent files** — `AGENTS.md` (root, for Codex) is a mirror of this file and differs only in its opening line. Change one, change the other. `frontend/CLAUDE.md` just imports `frontend/AGENTS.md`.
- **Other docs** — `RUNNING.md` covers run/setup detail; `Specta Technical Core Build Spec v1.md` (repo root) is the original product spec; `docs/specta-gap-analysis.md` tracks the build spec backlog (written 2026-07-25, its data-model section predates the V3 schema); `docs/specta-build-plan.md` tracks the phased work toward the build spec and supersedes `docs/specta-gap-analysis.md` (stale, pre-V3); designs and plans live in `docs/superpowers/`.
