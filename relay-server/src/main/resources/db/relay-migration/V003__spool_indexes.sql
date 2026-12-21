-- Index sender_peer_id and enqueued_at to eliminate full-table scans on per-sender quota checks and TTL purges.
CREATE INDEX IF NOT EXISTS idx_spooled_messages_sender ON spooled_messages(sender_peer_id);
CREATE INDEX IF NOT EXISTS idx_spooled_messages_enqueued_at ON spooled_messages(enqueued_at);
