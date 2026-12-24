/**
 * Build-time feature flags, mirroring the backend's own switches.
 *
 * `crawlerEnabled` mirrors `rfp.crawler.enabled`. Crawling supplier websites to discover products is a non-goal
 * of the build spec (§11) and was switched off by product decision on 2026-12-24, without removing the code —
 * see `docs/specta-build-plan.md`. While it is off the backend answers every scrape request with 409, so the
 * entry points are hidden rather than left to fail; existing crawl runs stay visible and cancellable.
 *
 * Set `NEXT_PUBLIC_CRAWLER_ENABLED=true` here and `RFP_CRAWLER_ENABLED=true` on the backend to bring it back.
 * Both have to agree: the flag only hides buttons, the backend is what actually refuses.
 */
export const crawlerEnabled = process.env.NEXT_PUBLIC_CRAWLER_ENABLED === 'true';
