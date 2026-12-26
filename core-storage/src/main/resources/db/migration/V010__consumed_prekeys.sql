-- V010__consumed_prekeys.sql
-- A used one-time pre-key is kept for a grace period before it is deleted, because the public
-- pre-key pool can hand the same key to two senders. NULL means unused.

ALTER TABLE signal_pre_keys ADD COLUMN consumed_at INTEGER;
