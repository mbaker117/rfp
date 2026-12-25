-- M5 (spec §6.7): how sure the system is of a suggestion, from what, and where it sends the line.
ALTER TABLE match_result
    ADD COLUMN confidence         REAL,
    -- Each signal behind the number, so that anybody can see why.
    ADD COLUMN confidence_signals JSONB,
    -- Null for results from before this, which are treated as needing review.
    ADD COLUMN route              TEXT CHECK (route IN ('auto_suggested','needs_review','not_found'));

-- What the system said at the moment a person decided. A later match overwrites match_result, and without this nobody
-- could tell how often a confident suggestion was overturned (§9).
ALTER TABLE match_decision
    ADD COLUMN suggested_product_id BIGINT REFERENCES product(id) ON DELETE SET NULL,
    ADD COLUMN confidence           REAL,
    ADD COLUMN route                TEXT,
    -- A person changed the suggestion because it was wrong. A change over price or availability does not count.
    ADD COLUMN overturned           BOOLEAN NOT NULL DEFAULT FALSE;
