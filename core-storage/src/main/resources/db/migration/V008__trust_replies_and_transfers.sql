CREATE TABLE blocked_peers (
  peer_id     TEXT PRIMARY KEY,
  reason      TEXT,
  blocked_at  INTEGER NOT NULL
);

ALTER TABLE messages ADD COLUMN reply_to_message_id TEXT;

ALTER TABLE file_transfers ADD COLUMN direction TEXT NOT NULL DEFAULT 'INCOMING';
ALTER TABLE file_transfers ADD COLUMN peer_id TEXT;

CREATE INDEX idx_file_transfers_conv_created ON file_transfers(conversation_id, created_at);
