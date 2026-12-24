-- A model's answer to one window of a tender (spec §5.3), so that a failed or repeated run pays only for what it has
-- not read yet. The key hashes the exact prompt, its version and the models that could answer, which is stricter than
-- the spec's (file, pages, version, model): any change to what is asked is a different key.
CREATE TABLE tender_window_cache (
    id         BIGSERIAL PRIMARY KEY,
    tenant_id  UUID NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001' REFERENCES tenant(id),
    cache_key  TEXT NOT NULL,
    answer     TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, cache_key)
);
