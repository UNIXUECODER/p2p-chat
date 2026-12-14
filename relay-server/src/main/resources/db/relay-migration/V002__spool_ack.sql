-- F-8c (pre-m6h-hardening-plan.md): tracks unacknowledged delivery attempts so poisoned
-- or persistently failing messages hit a hard redelivery cap instead of cycling forever.
ALTER TABLE spooled_messages ADD COLUMN redelivery_count INTEGER NOT NULL DEFAULT 0;
