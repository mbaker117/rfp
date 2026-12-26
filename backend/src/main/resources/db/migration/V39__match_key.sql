-- The text of a value without what only spelling changes: "Nonreversing" and "non-reversing" share one. MatchIndex fills
-- it when it rebuilds a product, which it does for every product once, because the way values are read changed.
ALTER TABLE product_index_value ADD COLUMN match_key TEXT;
