-- The voltages of a value that states several ("600V AC/300V DC"), which no single number can hold. A rating that names
-- neither AC nor DC is in both. Null for every other value. MatchIndex fills them when it rebuilds a product.
ALTER TABLE product_index_value
    ADD COLUMN volts_ac DOUBLE PRECISION[],
    ADD COLUMN volts_dc DOUBLE PRECISION[];
