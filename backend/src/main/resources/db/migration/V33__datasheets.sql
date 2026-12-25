-- The pages that show a product to a consultant (spec section 7, cut sheets). With a tender the sheet serves that
-- tender only; without one it is the catalog's, which an admin decides.
CREATE TABLE product_datasheet (
    id           BIGSERIAL PRIMARY KEY,
    tenant_id    UUID NOT NULL REFERENCES tenant(id),
    product_id   BIGINT NOT NULL REFERENCES product(id) ON DELETE CASCADE,
    tender_id    BIGINT REFERENCES tender(id) ON DELETE CASCADE,
    document_id  BIGINT NOT NULL REFERENCES document(id),
    page_from    INT NOT NULL CHECK (page_from >= 1),
    page_to      INT NOT NULL,
    created_by   BIGINT REFERENCES app_user(id) ON DELETE SET NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (page_to >= page_from)
);
CREATE UNIQUE INDEX product_datasheet_one_idx ON product_datasheet (product_id, COALESCE(tender_id, 0));
CREATE INDEX product_datasheet_document_idx ON product_datasheet (document_id);

-- Off by default: a catalog page also shows other products, and some catalogs print prices.
ALTER TABLE document_setup ADD COLUMN catalog_pages BOOLEAN NOT NULL DEFAULT FALSE;
