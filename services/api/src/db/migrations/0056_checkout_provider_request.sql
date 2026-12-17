-- Existing unbound attempts may already have succeeded under an unknown key.
ALTER TABLE payment_checkout_sessions ADD COLUMN IF NOT EXISTS provider_hash TEXT;
UPDATE payment_checkout_sessions SET provider_hash = 'unknown'
 WHERE status IN ('creating', 'failed') AND provider_hash IS NULL;
