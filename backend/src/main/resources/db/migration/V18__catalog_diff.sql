-- Catalog diffs (spec §3, §4.2 A8, §4.3): what changed, and what a lower-precedence source tried to change and
-- was not allowed to.
--
-- §4.2 A8 says a lower-precedence write "NEVER overwrites a higher-precedence value; it raises a catalog_diff".
-- Without this table that refusal is invisible: a reviewer corrects a breaking capacity, the next import's model
-- disagrees, the correction correctly survives — and nobody ever learns that the source and the catalog are at
-- odds. The refusal is the signal, not the noise.
CREATE TABLE catalog_diff (
    id             BIGSERIAL PRIMARY KEY,
    tenant_id      UUID NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001' REFERENCES tenant(id),
    ingest_id      BIGINT REFERENCES catalog_ingest(id) ON DELETE SET NULL,
    product_id     BIGINT REFERENCES product(id) ON DELETE CASCADE,   -- null for 'new'

    change         TEXT NOT NULL CHECK (change IN ('new','field_changed','disappeared','conflict_with_verified')),
    field          TEXT,                       -- the attribute name, null for a whole-product change
    old_value      TEXT,
    new_value      TEXT,
    -- Which source wanted the change, so a reviewer can weigh it without opening the source document.
    old_provenance TEXT,
    new_provenance TEXT,

    resolution     TEXT NOT NULL DEFAULT 'pending' CHECK (resolution IN ('pending','accepted','rejected')),
    resolved_by    UUID,
    resolved_at    TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT catalog_diff_resolved_pair CHECK ((resolved_by IS NULL) = (resolved_at IS NULL)),
    -- A resolved diff must say who resolved it; an unresolved one must not claim it was resolved.
    CONSTRAINT catalog_diff_resolution_state CHECK (
        (resolution = 'pending') = (resolved_at IS NULL)
    )
);

CREATE INDEX catalog_diff_tenant_idx  ON catalog_diff (tenant_id);
CREATE INDEX catalog_diff_ingest_idx  ON catalog_diff (ingest_id) WHERE ingest_id IS NOT NULL;
CREATE INDEX catalog_diff_product_idx ON catalog_diff (product_id) WHERE product_id IS NOT NULL;
-- The review queue's shape: everything still waiting, worst kind first.
CREATE INDEX catalog_diff_pending_idx ON catalog_diff (tenant_id, change) WHERE resolution = 'pending';

-- §4.2 A8 emits ingest_run stats. catalog_ingest is this system's ingest_run, so the counts go there rather
-- than into a second table that would have to be kept in step with it.
ALTER TABLE catalog_ingest ADD COLUMN products_inserted INT NOT NULL DEFAULT 0;
ALTER TABLE catalog_ingest ADD COLUMN products_updated  INT NOT NULL DEFAULT 0;
ALTER TABLE catalog_ingest ADD COLUMN attributes_written INT NOT NULL DEFAULT 0;
-- Writes refused because an existing value outranked the incoming one. A number that climbs run after run means
-- a source and the catalog disagree systematically, which is worth noticing before a client does.
ALTER TABLE catalog_ingest ADD COLUMN attributes_refused INT NOT NULL DEFAULT 0;
ALTER TABLE catalog_ingest ADD COLUMN records_flagged    INT NOT NULL DEFAULT 0;
