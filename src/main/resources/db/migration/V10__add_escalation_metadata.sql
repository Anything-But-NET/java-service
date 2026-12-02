ALTER TABLE core.escalations
    ADD COLUMN metadata JSONB;

CREATE INDEX idx_escalations_requester_email_created_at
    ON core.escalations (LOWER(requester_email), created_at DESC);
