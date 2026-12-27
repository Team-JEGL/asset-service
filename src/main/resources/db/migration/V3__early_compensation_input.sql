-- Bind the input, never the transient pre-confirmation response.
ALTER TABLE asset_opening ADD COLUMN early_compensation_hash TEXT
    CHECK (early_compensation_hash IS NULL OR
           (reservation_id IS NOT NULL AND length(early_compensation_hash) = 64));
