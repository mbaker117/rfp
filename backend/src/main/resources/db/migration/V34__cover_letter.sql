-- The cover letter of a tender's submittal (spec section 7): a draft a person reads, changes and approves.
CREATE TABLE document_letter (
    tender_id     BIGINT PRIMARY KEY REFERENCES tender(id) ON DELETE CASCADE,
    tenant_id     UUID NOT NULL REFERENCES tenant(id),
    body          TEXT NOT NULL,
    language      TEXT NOT NULL CHECK (language IN ('en','ar')),
    source        TEXT NOT NULL CHECK (source IN ('model','standard','human')),
    -- What the letter was about when it was written or approved. When that changes, an approval no longer covers it.
    facts_hash    TEXT NOT NULL,
    approved_by   BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    approved_at   TIMESTAMPTZ,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
