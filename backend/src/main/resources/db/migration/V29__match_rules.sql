-- Rules people write for the matcher (spec §6.6), and who a tender is for.
ALTER TABLE tender
    ADD COLUMN client_ref TEXT,
    ADD COLUMN consultant TEXT;

CREATE TABLE match_rule (
    id         BIGSERIAL PRIMARY KEY,
    tenant_id  UUID NOT NULL REFERENCES tenant(id),
    scope      TEXT NOT NULL CHECK (scope IN ('global','client','consultant','class','principal','tender')),
    -- The client, consultant, class, make or tender id. Compared without case or punctuation.
    scope_ref  TEXT,
    type       TEXT NOT NULL CHECK (type IN ('exclude','require','prefer','accessory_bundle','equal_allowed','equal_forbidden')),
    -- The conditions, in the language of RulePredicate.
    predicate  JSONB NOT NULL DEFAULT '{}',
    note       TEXT,
    -- Lower comes first.
    priority   INT NOT NULL DEFAULT 100,
    active     BOOLEAN NOT NULL DEFAULT TRUE,
    version    INT NOT NULL DEFAULT 1,
    source     TEXT NOT NULL DEFAULT 'manual' CHECK (source IN ('manual','correction')),
    -- Set: applies to this user's own tenders only. Anybody can sign up, so what an ordinary user teaches must not
    -- reach other people's tenders until an admin has shared it.
    user_id    BIGINT REFERENCES app_user(id) ON DELETE CASCADE,
    created_by BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT match_rule_scope_ref CHECK ((scope = 'global') = (scope_ref IS NULL))
);
CREATE INDEX match_rule_active_idx ON match_rule (tenant_id, scope) WHERE active;

ALTER TABLE match_result
    -- Every rule that changed this result, with its version at the time.
    ADD COLUMN rules_applied JSONB NOT NULL DEFAULT '[]',
    -- Products a rule adds to the one chosen. One that nobody offers is listed without a product id.
    ADD COLUMN accessories   JSONB NOT NULL DEFAULT '[]';

-- Who changed what (§3). Rows are only ever added.
CREATE TABLE audit_event (
    id        BIGSERIAL PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES tenant(id),
    -- No foreign key: the trail outlives the account.
    actor     BIGINT,
    action    TEXT NOT NULL,
    entity    TEXT NOT NULL,
    entity_id BIGINT,
    detail    JSONB,
    at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX audit_event_entity_idx ON audit_event (entity, entity_id);
CREATE FUNCTION audit_event_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_event rows cannot be changed or deleted';
END $$;
CREATE TRIGGER audit_event_append_only BEFORE UPDATE OR DELETE ON audit_event
    FOR EACH ROW EXECUTE FUNCTION audit_event_append_only();
