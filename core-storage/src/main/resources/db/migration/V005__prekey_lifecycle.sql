-- F-9 (DR-8): persist discovery sequence + bundle freshness per peer, and monotonic local daemon state.

ALTER TABLE peer_routes ADD COLUMN discovery_sequence INTEGER NOT NULL DEFAULT 0;
ALTER TABLE peer_routes ADD COLUMN bundle_fetched_at INTEGER NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS daemon_state (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
