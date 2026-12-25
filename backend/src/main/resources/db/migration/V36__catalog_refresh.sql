-- A new edition of a catalog is compared with the live one and waits for a person (spec section 4.3).

ALTER TABLE supplier ADD COLUMN refresh_days INT NOT NULL DEFAULT 30 CHECK (refresh_days BETWEEN 1 AND 3650);
-- When the live catalog was last known to be what the supplier publishes. Null: never.
ALTER TABLE supplier ADD COLUMN catalog_as_of TIMESTAMPTZ;
UPDATE supplier SET catalog_as_of = last_scraped_at;

-- A staged import changes nothing until its differences are resolved.
ALTER TABLE catalog_ingest ADD COLUMN staged BOOLEAN NOT NULL DEFAULT FALSE;
-- The whole document was read. Only then can a missing product be called missing.
ALTER TABLE catalog_ingest ADD COLUMN complete BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE catalog_staged_product (
    id               BIGSERIAL PRIMARY KEY,
    tenant_id        UUID NOT NULL REFERENCES tenant(id),
    ingest_id        BIGINT NOT NULL REFERENCES catalog_ingest(id) ON DELETE CASCADE,
    -- The live product this is an edition of; null for one the catalog does not have.
    product_id       BIGINT REFERENCES product(id) ON DELETE CASCADE,
    class_id         BIGINT REFERENCES product_class(id) ON DELETE SET NULL,
    class_confidence REAL,
    name             TEXT NOT NULL,
    mpn              TEXT,
    attributes       JSONB NOT NULL DEFAULT '{}',
    price            NUMERIC,
    currency         TEXT,
    page_from        INT,
    page_to          INT
);
CREATE INDEX catalog_staged_product_ingest_idx ON catalog_staged_product (ingest_id);
CREATE UNIQUE INDEX catalog_staged_product_live_idx ON catalog_staged_product (ingest_id, product_id) WHERE product_id IS NOT NULL;

-- Set for a difference that has not been applied. One without it is the record of a write that already happened.
ALTER TABLE catalog_diff ADD COLUMN staged_id BIGINT REFERENCES catalog_staged_product(id) ON DELETE CASCADE;
ALTER TABLE catalog_diff ADD COLUMN staged BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX catalog_diff_staged_idx ON catalog_diff (ingest_id, resolution) WHERE staged;
