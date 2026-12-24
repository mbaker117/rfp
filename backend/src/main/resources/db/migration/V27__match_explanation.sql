-- M3 (spec §6.4). The explanation is a sentence for people to read. Nothing is decided from it.
ALTER TABLE match_result
    ADD COLUMN explanation   TEXT,
    -- The model's order could not be used, so the line kept the order of retrieval.
    ADD COLUMN rerank_failed BOOLEAN NOT NULL DEFAULT FALSE;
