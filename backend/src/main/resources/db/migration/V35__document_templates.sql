ALTER TABLE document DROP CONSTRAINT document_kind_check;
ALTER TABLE document ADD CONSTRAINT document_kind_check
    CHECK (kind IN ('catalog','price_list','datasheet','feed','tender','other','output','template'));

-- The company's own Word and Excel templates (spec section 7). One is in use per document and language.
CREATE TABLE document_template (
    id           BIGSERIAL PRIMARY KEY,
    tenant_id    UUID NOT NULL REFERENCES tenant(id),
    kind         TEXT NOT NULL CHECK (kind IN ('letter','matrix_docx','matrix_xlsx','quote')),
    language     TEXT NOT NULL CHECK (language IN ('en','ar')),
    name         TEXT NOT NULL,
    document_id  BIGINT NOT NULL REFERENCES document(id),
    active       BOOLEAN NOT NULL DEFAULT TRUE,
    created_by   BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX document_template_active_idx ON document_template (tenant_id, kind, language) WHERE active;
CREATE INDEX document_template_document_idx ON document_template (document_id);
