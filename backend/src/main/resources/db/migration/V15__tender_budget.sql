-- Per-tender LLM spend ceiling (spec §5.3). $3 is the spec's default: the realistic cost of an 800-line BOQ is
-- well under it (§8.3), so the breaker exists to catch pathology — a runaway retry, a model that answers in
-- reasoning tokens — not to constrain a normal run.
--
-- Read against llm_call before each further call: at 80% it warns, at 100% the run stops and delivers partial
-- results plus review tasks, which is why the column lives on the tender rather than in configuration — a large
-- tender can be raised without raising everyone's.
ALTER TABLE tender ADD COLUMN budget_usd NUMERIC(12,2) NOT NULL DEFAULT 3.00;
