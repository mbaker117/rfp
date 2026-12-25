-- The provider's batch an import waits for (spec section 8.1). Its answers go into catalog_chunk_cache, then the import runs from there.
ALTER TABLE catalog_ingest ADD COLUMN batch_id TEXT;
ALTER TABLE catalog_ingest DROP CONSTRAINT catalog_ingest_status_check;
ALTER TABLE catalog_ingest ADD CONSTRAINT catalog_ingest_status_check CHECK (status IN ('PENDING', 'RUNNING', 'WAITING', 'DONE', 'FAILED'));
CREATE INDEX catalog_ingest_waiting_idx ON catalog_ingest (id) WHERE status = 'WAITING';
