-- What the matcher searches (spec §6.2). Derived data: MatchIndex rebuilds a product's rows whenever the product, its
-- attributes or a reviewer's correction changed, so these tables can be emptied at any time and nothing is lost.
--
-- Needed because values live in two places. product.attributes holds everything imported so far; product_attribute
-- holds what was published or corrected since V17, and wins. SQL cannot read "13 3/8" out of the first or rank
-- insulation class F below H, so both are resolved here once instead of in every query.
CREATE TABLE product_index (
    product_id  BIGINT PRIMARY KEY REFERENCES product(id) ON DELETE CASCADE,
    tenant_id   UUID NOT NULL REFERENCES tenant(id),
    source_hash TEXT NOT NULL,
    brand       TEXT,
    search_text TEXT NOT NULL,
    -- Variants of one product share this; null when a product has no part number to tell.
    family_key  TEXT
);
CREATE INDEX product_index_tenant_idx ON product_index (tenant_id, brand);

CREATE TABLE product_index_value (
    product_id BIGINT NOT NULL REFERENCES product_index(product_id) ON DELETE CASCADE,
    name       TEXT NOT NULL,
    num        DOUBLE PRECISION,
    num_hi     DOUBLE PRECISION,
    txt        TEXT NOT NULL,
    PRIMARY KEY (product_id, name)
);
CREATE INDEX product_index_value_idx ON product_index_value (name, num);

-- Null means "decide by name" (SafetyCritical in the code): a person can overrule it either way.
ALTER TABLE attribute_def ADD COLUMN safety_critical BOOLEAN;
ALTER TABLE attribute_def DROP CONSTRAINT IF EXISTS attribute_def_match_op_check;
ALTER TABLE attribute_def ADD CONSTRAINT attribute_def_match_op_check
    CHECK (match_op IN ('eq','gte','lte','range_contains','superset'));

ALTER TABLE match_result
    -- Why there is no product, or why the one shown needs a person.
    ADD COLUMN reason      TEXT,
    -- Requirements set aside to find this product. Never empty for a match that should not be trusted as it stands.
    ADD COLUMN relaxations TEXT[] NOT NULL DEFAULT '{}';
