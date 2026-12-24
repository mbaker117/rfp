-- Who settled a flagged tender line, and when (spec §5.1 E6). review_reasons is kept after a line is settled: it is
-- how the review rate of §9 is measured.
ALTER TABLE tender_line
    ADD COLUMN reviewed_at TIMESTAMPTZ,
    ADD COLUMN reviewed_by BIGINT REFERENCES app_user(id) ON DELETE SET NULL;
