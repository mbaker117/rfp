-- Source documents (spec §3, §4.2 A1: "Hash file → dedupe → document row with kind/edition/lang. Same hash =
-- no-op (idempotency)").
--
-- Built now because the review queue needs it. §4.2 A7 says the reviewer sees "record + rendered source crop
-- (from anchor)", and a crop cannot be rendered from a file nobody kept: until now an uploaded catalog was
-- parsed and thrown away, so every anchor pointed at a page that no longer existed anywhere.
CREATE TABLE document (
    id           BIGSERIAL PRIMARY KEY,
    tenant_id    UUID NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001' REFERENCES tenant(id),
    supplier_id  BIGINT REFERENCES supplier(id) ON DELETE SET NULL,

    -- sha256 of the bytes. The dedupe key and the cache key: re-uploading the same edition is a no-op, which is
    -- what makes A1 idempotent and what stops a nervous user paying twice for the same parse.
    file_hash    TEXT NOT NULL,
    filename     TEXT NOT NULL,
    content_type TEXT,
    byte_size    BIGINT NOT NULL,
    pages        INT,
    kind         TEXT NOT NULL CHECK (kind IN ('catalog','price_list','datasheet','feed','tender','other')),
    edition      TEXT,                       -- the publisher's own edition label, where the file states one
    lang         TEXT,

    -- Where the bytes are. A file URI under rfp.documents.dir rather than bytea: a 200 MB catalog in a column
    -- makes every backup and every query that touches the row carry it.
    storage_uri  TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    -- Per tenant, not globally: two tenants may legitimately hold the same published catalog, and a global
    -- constraint would make the second upload silently adopt the first tenant's row.
    UNIQUE (tenant_id, file_hash)
);

CREATE INDEX document_tenant_idx   ON document (tenant_id);
CREATE INDEX document_supplier_idx ON document (supplier_id) WHERE supplier_id IS NOT NULL;

-- Which document a value was read from. V17 added the column without a target to point at.
ALTER TABLE product_attribute
    ADD CONSTRAINT product_attribute_document_fk
    FOREIGN KEY (source_document_id) REFERENCES document(id) ON DELETE SET NULL;

-- The ingest run's document, so a run can be traced back to the exact bytes it read.
ALTER TABLE catalog_ingest ADD COLUMN document_id BIGINT REFERENCES document(id) ON DELETE SET NULL;
