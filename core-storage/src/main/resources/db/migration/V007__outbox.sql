-- F-8b: persistent outbox for at-least-once outbound delivery and typed failure tracking.

CREATE TABLE IF NOT EXISTS outbox (
    message_id       TEXT PRIMARY KEY REFERENCES messages(message_id) ON DELETE CASCADE,
    target_peer_id   TEXT NOT NULL,
    attempts         INTEGER NOT NULL DEFAULT 0,
    next_attempt_at  INTEGER NOT NULL,
    last_error       TEXT,
    relay_stored     INTEGER NOT NULL DEFAULT 0,
    sent_resends     INTEGER NOT NULL DEFAULT 0,
    created_at       INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_outbox_due ON outbox(next_attempt_at);
