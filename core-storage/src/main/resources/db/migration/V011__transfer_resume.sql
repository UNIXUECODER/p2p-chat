-- V011__transfer_resume.sql
-- What an unfinished file transfer needs to continue after a restart. The key is removed once
-- the transfer is completed or cancelled.

ALTER TABLE file_transfers ADD COLUMN file_key BLOB;
ALTER TABLE file_transfers ADD COLUMN peer_address TEXT;
