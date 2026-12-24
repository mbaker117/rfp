-- Class classification by embedding (spec §4.2 A5: alias, then similarity to class centroids, then a selection).
--
-- The vectors are plain REAL[] and compared in the application, not pgvector. There is one per product class, a few
-- hundred rows, and comparing a few hundred vectors takes well under a millisecond, so an index would add nothing.
-- CREATE EXTENSION would cost something: it fails on a server without pgvector installed, and a failed migration
-- stops the application from starting. Searching products by vector (§6.3) is what will need the extension.
CREATE TABLE class_embedding (
    id           BIGSERIAL PRIMARY KEY,
    tenant_id    UUID NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001' REFERENCES tenant(id),
    class_id     BIGINT NOT NULL REFERENCES product_class(id) ON DELETE CASCADE,
    -- Vectors of different models are not comparable, so each says which model made it (§4.1). Changing model
    -- adds rows beside the old ones; nothing is ever compared across the two.
    model        TEXT NOT NULL,
    centroid     REAL[] NOT NULL,
    -- sha256 of the texts averaged into the centroid: unchanged texts are not embedded again.
    content_hash TEXT NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (class_id, model)
);
CREATE INDEX class_embedding_tenant_idx ON class_embedding (tenant_id, model);

-- Other names a class goes by. The first rung of A5 and the only deterministic one: once "Motor, AC" has been
-- resolved to AC Motor it is never asked about again, so one name cannot end up in two classes.
CREATE TABLE class_alias (
    id         BIGSERIAL PRIMARY KEY,
    tenant_id  UUID NOT NULL DEFAULT '00000000-0000-0000-0000-000000000001' REFERENCES tenant(id),
    alias      TEXT NOT NULL,              -- lower case, punctuation removed; see ClassResolver.normalize
    class_id   BIGINT NOT NULL REFERENCES product_class(id) ON DELETE CASCADE,
    -- How it was decided, so an alias a model chose can be told from one a person confirmed.
    source     TEXT NOT NULL CHECK (source IN ('human','embedding','selected','lexical')),
    confidence REAL NOT NULL CHECK (confidence >= 0 AND confidence <= 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, alias)
);
