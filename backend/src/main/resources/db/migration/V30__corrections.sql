-- What people decide about a match, what they correct, and what is learned from it (spec §3, §6.8).

-- The person's choice for a line. match_result stays what the system suggested, so the two can be compared.
CREATE TABLE match_decision (
    id         BIGSERIAL PRIMARY KEY,
    tenant_id  UUID NOT NULL REFERENCES tenant(id),
    line_id    BIGINT NOT NULL UNIQUE REFERENCES tender_line(id) ON DELETE CASCADE,
    outcome    TEXT NOT NULL CHECK (outcome IN ('product','not_found','no_bid')),
    product_id BIGINT REFERENCES product(id),
    user_id    BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    decided_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT match_decision_product CHECK ((outcome = 'product') = (product_id IS NOT NULL))
);

-- A phrase that means one product or one class. At most one meaning is active at a time.
CREATE TABLE match_alias (
    id           BIGSERIAL PRIMARY KEY,
    tenant_id    UUID NOT NULL REFERENCES tenant(id),
    -- As phrase() writes it: lower case, without punctuation.
    alias        TEXT NOT NULL,
    product_id   BIGINT REFERENCES product(id) ON DELETE CASCADE,
    class_id     BIGINT REFERENCES product_class(id) ON DELETE CASCADE,
    -- pending: an ordinary user proposed it. conflict: the phrase already means something else. Both wait for an admin.
    status       TEXT NOT NULL CHECK (status IN ('active','off','pending','conflict')),
    source       TEXT NOT NULL CHECK (source IN ('correction','manual')),
    version      INT NOT NULL DEFAULT 1,
    requested_by BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT match_alias_one_target CHECK ((product_id IS NULL) <> (class_id IS NULL))
);
CREATE UNIQUE INDEX match_alias_active_idx ON match_alias (tenant_id, alias) WHERE status = 'active';

CREATE TABLE correction (
    id                   BIGSERIAL PRIMARY KEY,
    tenant_id            UUID NOT NULL REFERENCES tenant(id),
    -- Goes with the tender: it holds the tender's words. What was learned from it with consent stays.
    line_id              BIGINT NOT NULL REFERENCES tender_line(id) ON DELETE CASCADE,
    line_context         JSONB NOT NULL,
    suggested_product_id BIGINT REFERENCES product(id) ON DELETE SET NULL,
    chosen_product_id    BIGINT REFERENCES product(id) ON DELETE SET NULL,
    -- Everything that was shown and not chosen.
    rejected_product_ids BIGINT[] NOT NULL DEFAULT '{}',
    outcome              TEXT NOT NULL CHECK (outcome IN ('product','not_found','no_bid')),
    reason               TEXT NOT NULL CHECK (reason IN ('wrong_class','attr_mismatch','preference','availability','consultant_req','price','other')),
    learn_scope          TEXT NOT NULL CHECK (learn_scope IN ('none','tender','client','consultant','alias_global')),
    note                 TEXT,
    -- False when the reason says nothing about whether the match was right, so ranking must not be trained on it.
    relevance            BOOLEAN NOT NULL,
    rule_id              BIGINT REFERENCES match_rule(id) ON DELETE SET NULL,
    alias_id             BIGINT REFERENCES match_alias(id) ON DELETE SET NULL,
    created_by           BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX correction_line_idx ON correction (line_id);
