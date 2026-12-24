-- Per-call LLM telemetry (spec §3, §8.2): cost per tender and cost per SKU are day-one metrics, and no phase
-- can be gated on harness numbers while token spend is invisible.
CREATE TABLE llm_call (
    id              BIGSERIAL PRIMARY KEY,
    task            VARCHAR(64)  NOT NULL,          -- which prompt ran: parse_catalog_chunk, parse_tender_lines, ...
    model           VARCHAR(128) NOT NULL,
    provider        VARCHAR(32)  NOT NULL,
    prompt_version  VARCHAR(64),                    -- set for prompts that carry one (e.g. CATALOG_PROMPT_VERSION)
    input_tokens    INTEGER      NOT NULL DEFAULT 0,
    output_tokens   INTEGER      NOT NULL DEFAULT 0,
    cached_tokens   INTEGER      NOT NULL DEFAULT 0,
    cost_usd        NUMERIC(12,6),                  -- null when the model has no configured price
    latency_ms      INTEGER      NOT NULL DEFAULT 0,
    truncated       BOOLEAN      NOT NULL DEFAULT FALSE,
    failed          BOOLEAN      NOT NULL DEFAULT FALSE,
    error_message   VARCHAR(512),
    tender_id       BIGINT REFERENCES tender(id) ON DELETE SET NULL,
    ingest_id       BIGINT REFERENCES catalog_ingest(id) ON DELETE SET NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- The reporting shapes: spend per run, and spend per task over a window.
CREATE INDEX idx_llm_call_tender ON llm_call(tender_id) WHERE tender_id IS NOT NULL;
CREATE INDEX idx_llm_call_ingest ON llm_call(ingest_id) WHERE ingest_id IS NOT NULL;
CREATE INDEX idx_llm_call_task_created ON llm_call(task, created_at);
