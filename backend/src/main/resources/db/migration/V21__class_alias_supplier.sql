-- A class alias learned from a catalog applies to that catalog's supplier only.
--
-- The name and the sample products behind a machine's decision come from an uploaded file, which is untrusted. Applied
-- to every supplier, one misleading catalog would permanently misfile everybody else's products. An alias a person
-- confirmed (source 'human', no supplier) still applies to all of them.
ALTER TABLE class_alias ADD COLUMN supplier_id BIGINT REFERENCES supplier(id) ON DELETE CASCADE;
-- Machine aliases stored before this do not say whose they were. They are derived again on the next import.
DELETE FROM class_alias WHERE source <> 'human';
ALTER TABLE class_alias ADD CONSTRAINT class_alias_machine_has_supplier CHECK (source = 'human' OR supplier_id IS NOT NULL);
ALTER TABLE class_alias DROP CONSTRAINT class_alias_tenant_id_alias_key;
ALTER TABLE class_alias ADD CONSTRAINT class_alias_scope_key UNIQUE NULLS NOT DISTINCT (tenant_id, supplier_id, alias);
