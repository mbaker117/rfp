-- M4 (spec §6.5): the verdict on a line as a whole, computed in code from the verdict on each requirement.
ALTER TABLE match_result
    -- COMPLIANT, DEVIATION or UNVERIFIABLE. Null for a line with no product, and for results from before this.
    ADD COLUMN line_verdict   TEXT CHECK (line_verdict IN ('COMPLIANT','DEVIATION','UNVERIFIABLE')),
    -- Which rules produced it: a verdict nobody can reproduce cannot be defended.
    ADD COLUMN engine_version TEXT;

-- False: the property is shown with its verdict and decides nothing (§2.1).
ALTER TABLE attribute_def ADD COLUMN required_for_compliance BOOLEAN NOT NULL DEFAULT TRUE;
