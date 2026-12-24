-- Tenancy (spec §3: tenant_id on every table; §11: cross-tenant learning is contractually excluded).
--
-- This lands before product_attribute (V17) on purpose. Retrofitting a tenant discriminator after the attribute
-- layer ships means rewriting far more rows and far more queries, and every query written in between would be
-- written without it.
--
-- Scoping is enforced by Hibernate's @TenantId on each entity, which both filters reads and populates writes, so
-- a forgotten WHERE clause cannot leak across tenants through the ORM. Postgres row-level security would add
-- defence in depth beneath that; it is deliberately NOT enabled here — see docs/specta-build-plan.md for why.

CREATE TABLE tenant (
    id          UUID PRIMARY KEY,
    name        TEXT NOT NULL,
    slug        TEXT NOT NULL UNIQUE,            -- stable handle for config and support, never the display name
    active      BOOLEAN NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- One tenant for everything that already exists. A fixed UUID rather than a generated one so that the value is
-- the same in every environment: a backfill whose id differs per database makes support and fixtures guesswork.
INSERT INTO tenant (id, name, slug)
VALUES ('00000000-0000-0000-0000-000000000001', 'Default', 'default');

-- Every tenant-scoped table. DEFAULT is set so the backfill needs no UPDATE pass and so a row inserted by a
-- path that has not been tenant-scoped yet lands in the default tenant rather than failing NOT NULL at runtime;
-- the ORM supplies the real value on every write it makes.
DO $$
DECLARE
    t TEXT;
    tenant_scoped TEXT[] := ARRAY[
        'app_user',
        'supplier',
        'product_class', 'attribute_def', 'attribute_alias',
        'product', 'product_price', 'product_price_history',
        'catalog_ingest', 'catalog_chunk_cache',
        'tender', 'tender_line', 'tender_supplier', 'match_result',
        'proposal', 'proposal_line',
        'crawl_run', 'crawl_url', 'crawl_product_observation',
        'llm_call'
    ];
BEGIN
    FOREACH t IN ARRAY tenant_scoped LOOP
        EXECUTE format(
            'ALTER TABLE %I ADD COLUMN tenant_id UUID NOT NULL
                 DEFAULT ''00000000-0000-0000-0000-000000000001''
                 REFERENCES tenant(id)', t);
        -- Every tenant-scoped read filters on tenant_id, so it leads each index.
        EXECUTE format('CREATE INDEX %I ON %I (tenant_id)', t || '_tenant_idx', t);
    END LOOP;
END $$;

-- unit_conversion and shedlock are deliberately NOT scoped: a metre is a metre in every tenant, and shedlock is
-- infrastructure. Scoping reference data would mean every tenant maintaining its own copy of physics.

-- Uniqueness has to become per-tenant, or one tenant's catalog blocks another's. A product class named
-- "AC Motor" must be able to exist once per tenant.
ALTER TABLE product_class DROP CONSTRAINT IF EXISTS product_class_name_key;
CREATE UNIQUE INDEX product_class_tenant_name_uq ON product_class (tenant_id, lower(name));

DROP INDEX IF EXISTS supplier_name_idx;   -- a unique index in V3, not a constraint
CREATE UNIQUE INDEX supplier_tenant_name_uq ON supplier (tenant_id, lower(name));

-- app_user.username stays globally unique. Login happens before any tenant is known — the credential is what
-- identifies the tenant, not the other way round — so a per-tenant username would require the tenant to be named
-- at the login form. That is a product decision, recorded in docs/specta-build-plan.md; the global form is the
-- reversible one, because narrowing a unique constraint later is a migration and widening it is a data merge.
