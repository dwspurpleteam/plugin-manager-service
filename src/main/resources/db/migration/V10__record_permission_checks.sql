CREATE TABLE permission_check_event
(
    event_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    activation_id UUID REFERENCES plugin_activation (activation_id),
    call_id       VARCHAR(255) NOT NULL,
    kind          TEXT NOT NULL CHECK (kind IN ('EVENT', 'MEDIA', 'ACTION')),
    allowed       BOOLEAN NOT NULL,
    checked_at    TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    CHECK (activation_id IS NOT NULL OR NOT allowed)
);

CREATE INDEX permission_check_activity_idx ON permission_check_event (activation_id, checked_at DESC)
    WHERE activation_id IS NOT NULL;
CREATE INDEX permission_check_retention_idx ON permission_check_event (checked_at, event_id);
