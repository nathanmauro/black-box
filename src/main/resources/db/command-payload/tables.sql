CREATE TABLE IF NOT EXISTS command_payload_budget (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    next_position BIGINT NOT NULL,
    used_bytes BIGINT NOT NULL CHECK (used_bytes >= 0)
)
@@
INSERT INTO command_payload_budget (id, next_position, used_bytes)
VALUES (1, 0, 0) ON CONFLICT (id) DO NOTHING
@@
CREATE TABLE IF NOT EXISTS command_full_payloads (
    event_id TEXT NOT NULL PRIMARY KEY REFERENCES agent_events(id) ON DELETE CASCADE,
    retained_position BIGINT NOT NULL UNIQUE,
    expires_at_ms BIGINT NOT NULL,
    payload_bytes BIGINT NOT NULL CHECK (payload_bytes > 0),
    redacted_json TEXT NOT NULL
)
@@
CREATE INDEX IF NOT EXISTS idx_command_full_payloads_expiry ON command_full_payloads(expires_at_ms)
@@
