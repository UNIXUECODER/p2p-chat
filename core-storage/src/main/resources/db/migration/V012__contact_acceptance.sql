-- V012__contact_acceptance.sql
-- 0 marks a contact the app created for someone who contacted the user and has not been accepted.
-- Existing rows count as accepted.

ALTER TABLE contacts ADD COLUMN accepted INTEGER NOT NULL DEFAULT 1;
