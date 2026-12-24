-- The Line Contract (spec §5.1 E3-E4, §13A): where a tender line came from, everything extracted from it, and why it
-- needs a person.
ALTER TABLE tender_line
    -- Document order. Ids only happen to follow it, and a composite split during review adds lines in the middle.
    ADD COLUMN position       INT     NOT NULL DEFAULT 0,
    -- Null on lines extracted before this: their file was never kept, so there is nothing to point at.
    ADD COLUMN source_anchor  JSONB,
    ADD COLUMN extracted      JSONB,
    ADD COLUMN needs_review   BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN review_reasons TEXT[]  NOT NULL DEFAULT '{}';
CREATE INDEX tender_line_review_idx ON tender_line (tender_id) WHERE needs_review;

ALTER TABLE tender
    ADD COLUMN document_id       BIGINT REFERENCES document(id) ON DELETE SET NULL,
    -- What applies to the whole document: unread pages, numbering gaps, every row skipped and why.
    ADD COLUMN extraction_report JSONB;

-- Re-running a match has always set 'pending_match', which this constraint refused.
ALTER TABLE tender DROP CONSTRAINT tender_status_check;
ALTER TABLE tender ADD CONSTRAINT tender_status_check
    CHECK (status IN ('uploading','extracting','pending_match','matching','done','failed'));
