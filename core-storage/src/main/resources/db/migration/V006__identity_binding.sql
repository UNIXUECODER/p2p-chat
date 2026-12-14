-- V006__identity_binding.sql (F-5 / DR-4)
-- Tracks inbound-pinned Signal identities as provisional (1) until verified by an Ed25519
-- identity-binding signature tying the Signal key to the sender's libp2p peer ID.
ALTER TABLE signal_identities ADD COLUMN provisional INTEGER NOT NULL DEFAULT 0;
