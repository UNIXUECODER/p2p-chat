-- Durable discovery record & @handle registry for relay-server (relay-discovery.sqlite).
CREATE TABLE IF NOT EXISTS discovery_records (
    peer_id TEXT PRIMARY KEY,
    payload BLOB NOT NULL,
    expires_at INTEGER NOT NULL,
    sequence INTEGER NOT NULL,
    handle TEXT
);

CREATE INDEX IF NOT EXISTS idx_discovery_records_handle
    ON discovery_records(handle)
    WHERE handle IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_discovery_records_expires_at
    ON discovery_records(expires_at);
