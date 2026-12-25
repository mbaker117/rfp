-- Documents made from a tender (spec section 7): what a person sets once, and every revision that was prepared.

CREATE TABLE document_setup (
    tender_id     BIGINT PRIMARY KEY REFERENCES tender(id) ON DELETE CASCADE,
    tenant_id     UUID NOT NULL REFERENCES tenant(id),
    project_name  TEXT,
    project_ref   TEXT,
    bidder        TEXT,
    signatory     TEXT,
    language      TEXT NOT NULL DEFAULT 'en' CHECK (language IN ('en','ar')),
    digits        TEXT NOT NULL DEFAULT 'latin' CHECK (digits IN ('latin','arabic')),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A revision is never changed. `snapshot` is everything the files were made from, so they can be made again.
CREATE TABLE document_revision (
    id            BIGSERIAL PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES tenant(id),
    tender_id     BIGINT NOT NULL REFERENCES tender(id) ON DELETE CASCADE,
    revision      INT NOT NULL,
    draft         BOOLEAN NOT NULL,
    input_hash    TEXT NOT NULL,
    -- Text and not jsonb: jsonb reorders keys, and the hash is of these very characters.
    snapshot      TEXT NOT NULL,
    created_by    BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tender_id, revision)
);

CREATE TABLE document_revision_file (
    revision_id   BIGINT NOT NULL REFERENCES document_revision(id) ON DELETE CASCADE,
    kind          TEXT NOT NULL,
    document_id   BIGINT NOT NULL REFERENCES document(id),
    PRIMARY KEY (revision_id, kind)
);
CREATE INDEX document_revision_file_document_idx ON document_revision_file (document_id);

ALTER TABLE document DROP CONSTRAINT document_kind_check;
ALTER TABLE document ADD CONSTRAINT document_kind_check
    CHECK (kind IN ('catalog','price_list','datasheet','feed','tender','other','output'));
