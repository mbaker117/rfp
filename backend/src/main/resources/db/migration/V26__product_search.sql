-- Retrieval over the match index (spec §6.3).
ALTER TABLE product_index ADD COLUMN tsv TSVECTOR GENERATED ALWAYS AS (to_tsvector('simple', search_text)) STORED;
CREATE INDEX product_index_tsv_idx ON product_index USING GIN (tsv);

-- Part numbers are compared by trigram. The extension ships with Postgres but not with every minimal install, and a
-- failed migration stops the application, so its absence only costs that one signal (ProductRetriever checks).
DO $$ BEGIN
    CREATE EXTENSION IF NOT EXISTS pg_trgm;
EXCEPTION WHEN OTHERS THEN
    RAISE NOTICE 'pg_trgm is not available: %', SQLERRM;
END $$;

-- One vector per product and model, compared in the application over products that already passed the hard filter.
-- Not pgvector: it is missing from the servers in use, and an approximate index searched before the filter would
-- return neighbours the filter then throws away. source_hash is product_index's: another hash means another text.
CREATE TABLE product_embedding (
    product_id  BIGINT NOT NULL REFERENCES product(id) ON DELETE CASCADE,
    tenant_id   UUID   NOT NULL REFERENCES tenant(id),
    model       TEXT   NOT NULL,
    source_hash TEXT   NOT NULL,
    vec         REAL[] NOT NULL,
    PRIMARY KEY (product_id, model)
);
