-- The attribute layer (spec §3, §4.2 A8, rule 4): one row per (product, attribute), each carrying where the
-- value came from, how sure we are, and where to look in the source.
--
-- Today's `product.attributes` JSONB blob cannot answer any of those. It cannot say that a human verified the
-- breaking capacity and a model guessed the IP rating, so a later import overwrites the verified value with the
-- guess — which is the whole reason §4.2's publish step is a *precedence merge* and not an upsert. The blob
-- stays for now and is migrated in P1.7's publish path; nothing is dropped in this migration.

CREATE TABLE product_attribute (
    id               BIGSERIAL PRIMARY KEY,
    tenant_id        UUID NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001' REFERENCES tenant(id),
    product_id       BIGINT NOT NULL REFERENCES product(id) ON DELETE CASCADE,
    attr_def_id      BIGINT NOT NULL REFERENCES attribute_def(id) ON DELETE CASCADE,

    -- The value, split by type so the matcher compares numbers as numbers. value_num_hi is the upper bound of a
    -- range ("63-100 A adjustable" -> 63 / 100), which §4.2 A4 requires and a single column cannot express.
    value_num        NUMERIC,
    value_num_hi     NUMERIC,
    value_text       TEXT,
    value_bool       BOOLEAN,
    unit             TEXT,
    -- value_num converted to the attribute_def's canonical unit. The matcher reads this and only this, so a
    -- product in inches and a line in millimetres can be compared at all.
    value_canonical  NUMERIC,

    -- Field-level precedence (§4.2 A8): human > feed > decoder > cert_registry > llm_parse > scrape.
    -- A lower-precedence write NEVER overwrites a higher-precedence value; it raises a catalog_diff instead.
    provenance       TEXT NOT NULL CHECK (provenance IN
                         ('human','feed','decoder','cert_registry','llm_parse','scrape')),
    confidence       REAL NOT NULL DEFAULT 1.0 CHECK (confidence >= 0 AND confidence <= 1),

    -- Rule 4: every extracted value is traceable to its source. A value with no anchor cannot be shown to a
    -- reviewer as a source crop, and A6 validates anchor presence.
    source_document_id BIGINT,
    source_anchor    JSONB,                      -- {"page":12,"bbox":[..]} or {"sheet":"S1","cell":"D14"}
    source_span      TEXT,                       -- the verbatim characters the value was read from

    verified_by      UUID,
    verified_at      TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    -- One value per attribute per product: the merge decides which write wins, so two rows for the same
    -- attribute would mean the merge did not run.
    UNIQUE (product_id, attr_def_id),

    -- Exactly one value column is populated. Without this an "empty" attribute row could exist and be read as a
    -- stated value, which is the difference between DEVIATION and UNVERIFIABLE in a compliance verdict.
    CONSTRAINT product_attribute_one_value CHECK (
        (value_num IS NOT NULL)::int + (value_text IS NOT NULL)::int + (value_bool IS NOT NULL)::int = 1
    ),
    -- A range's upper bound requires a lower bound, and must not be below it.
    CONSTRAINT product_attribute_range CHECK (
        value_num_hi IS NULL OR (value_num IS NOT NULL AND value_num_hi >= value_num)
    ),
    -- Human and feed values are not guesses; recording them at a lower confidence would let a validator
    -- quietly route a verified value into review.
    CONSTRAINT product_attribute_trusted_confidence CHECK (
        provenance NOT IN ('human','feed','decoder') OR confidence = 1.0
    ),
    -- verified_by and verified_at travel together or not at all.
    CONSTRAINT product_attribute_verified_pair CHECK (
        (verified_by IS NULL) = (verified_at IS NULL)
    )
);

CREATE INDEX product_attribute_tenant_idx  ON product_attribute (tenant_id);
CREATE INDEX product_attribute_product_idx ON product_attribute (product_id);
-- The matching engine's shape: every product in a class that satisfies a bound on one attribute.
CREATE INDEX product_attribute_def_value_idx ON product_attribute (attr_def_id, value_canonical);
-- A6's anchor-presence validator, and the review queue's "show me the unanchored values" filter.
CREATE INDEX product_attribute_unanchored_idx ON product_attribute (tenant_id)
    WHERE source_anchor IS NULL AND provenance <> 'human';

-- Plausibility bounds per attribute (§4.2 A6): a 6,300 A breaking capacity is a decimal-point error, not a
-- product. Null means no bound is known, which is honest; a made-up bound would reject real products.
ALTER TABLE attribute_def ADD COLUMN plausible_min NUMERIC;
ALTER TABLE attribute_def ADD COLUMN plausible_max NUMERIC;
-- Required for a complete record of this class (§4.2 A6 completeness, §4.4 safety-critical attributes).
ALTER TABLE attribute_def ADD COLUMN required BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE attribute_def ADD CONSTRAINT attribute_def_plausible_range
    CHECK (plausible_min IS NULL OR plausible_max IS NULL OR plausible_min <= plausible_max);

-- Product lifecycle (§3): an obsolete SKU referenced by an old tender is a lifecycle guard, not a match, and
-- deleting it would break the tender that quoted it.
ALTER TABLE product ADD COLUMN lifecycle TEXT NOT NULL DEFAULT 'active'
    CHECK (lifecycle IN ('active','obsolete','superseded','pending_review'));
ALTER TABLE product ADD COLUMN superseded_by BIGINT REFERENCES product(id);
-- §4.1: sellable is set ONLY from a T0 distributor file. Null means unknown, which is not the same as false —
-- a product we cannot confirm is sellable must not be silently excluded from matching.
ALTER TABLE product ADD COLUMN sellable BOOLEAN;
ALTER TABLE product ADD COLUMN current_version INT NOT NULL DEFAULT 1;
ALTER TABLE product ADD COLUMN class_confidence REAL;

CREATE INDEX product_lifecycle_idx ON product (tenant_id, lifecycle);
