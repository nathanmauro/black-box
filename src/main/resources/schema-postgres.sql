-- PostgreSQL canonical schema. Timestamp/JSON text preserves the existing wire and history format.
CREATE TABLE IF NOT EXISTS agent_sessions (
    id TEXT PRIMARY KEY,
    source TEXT NOT NULL,
    client_session_id TEXT NOT NULL,
    title TEXT NOT NULL,
    title_rank INTEGER NOT NULL DEFAULT 1,
    cwd TEXT,
    summary TEXT,
    started_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    event_count INTEGER NOT NULL DEFAULT 0,
    spawned_by TEXT,
    first_human_turn TEXT,
    summary_source TEXT,
    UNIQUE (source, client_session_id)
);

CREATE INDEX IF NOT EXISTS idx_agent_sessions_last_seen
    ON agent_sessions (last_seen_at DESC);

CREATE INDEX IF NOT EXISTS idx_agent_sessions_client_session
    ON agent_sessions (client_session_id);

CREATE TABLE IF NOT EXISTS project_aliases (
    id TEXT PRIMARY KEY,
    alias_key TEXT NOT NULL UNIQUE,
    canonical_key TEXT NOT NULL,
    source TEXT NOT NULL,
    created_at TEXT NOT NULL,
    CHECK (alias_key <> canonical_key)
);

CREATE INDEX IF NOT EXISTS idx_project_aliases_canonical
    ON project_aliases (canonical_key);

CREATE TABLE IF NOT EXISTS agent_events (
    id TEXT PRIMARY KEY,
    session_id TEXT NOT NULL,
    source TEXT NOT NULL,
    client_session_id TEXT NOT NULL,
    turn_id TEXT,
    event_type TEXT NOT NULL,
    role TEXT,
    text TEXT,
    tool_name TEXT,
    tool_input_json TEXT,
    tool_output_json TEXT,
    metadata_json TEXT,
    observed_at TEXT NOT NULL,
    human_text TEXT,
    recorded_project TEXT,
    project_key TEXT,
    FOREIGN KEY (session_id) REFERENCES agent_sessions(id)
);

CREATE INDEX IF NOT EXISTS idx_agent_events_session_observed
    ON agent_events (session_id, observed_at DESC);

CREATE INDEX IF NOT EXISTS idx_agent_events_observed
    ON agent_events (observed_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_agent_events_source_type
    ON agent_events (source, event_type, observed_at DESC);

CREATE INDEX IF NOT EXISTS idx_agent_events_tool_observed
    ON agent_events (tool_name, observed_at DESC);

-- Upgrades for databases created before human-turn classification.
ALTER TABLE agent_sessions ADD COLUMN IF NOT EXISTS first_human_turn TEXT;
ALTER TABLE agent_sessions ADD COLUMN IF NOT EXISTS summary_source TEXT;
ALTER TABLE agent_events ADD COLUMN IF NOT EXISTS human_text TEXT;

CREATE INDEX IF NOT EXISTS idx_agent_events_human
    ON agent_events (observed_at DESC, id DESC) WHERE human_text IS NOT NULL;

-- Run corrections to existing project keys once. Older writers still leave new keys null.
CREATE TABLE IF NOT EXISTS event_project_migrations (
    revision INTEGER PRIMARY KEY
);

-- Classifier version the stored human_text/first_human_turn were derived under (HumanTurns.VERSION).
CREATE TABLE IF NOT EXISTS human_turn_state (
    id INTEGER PRIMARY KEY,
    version INTEGER NOT NULL,
    updated_at TEXT NOT NULL
);

-- Reserved and bound in the same event transaction; no raw original request is retained.
CREATE TABLE IF NOT EXISTS event_capture_receipts (
    source TEXT NOT NULL,
    client_session_id TEXT NOT NULL,
    capture_id TEXT NOT NULL,
    request_hash TEXT NOT NULL,
    event_id TEXT UNIQUE,
    PRIMARY KEY (source, client_session_id, capture_id),
    FOREIGN KEY (event_id) REFERENCES agent_events(id) ON DELETE RESTRICT
);

-- Explicit replacement evidence is append-only after commit. The nullable new ID is bound
-- in the same transaction as the event (as with event_capture_receipts).
CREATE TABLE IF NOT EXISTS decision_replacements (
    superseded_event_id TEXT PRIMARY KEY REFERENCES agent_events(id),
    superseding_event_id TEXT UNIQUE REFERENCES agent_events(id),
    created_at TEXT NOT NULL,
    CHECK (superseded_event_id <> superseding_event_id)
);

CREATE TABLE IF NOT EXISTS event_judgments (
    event_id TEXT PRIMARY KEY REFERENCES agent_events(id),
    session_id TEXT NOT NULL,
    beat_id TEXT NOT NULL,
    judge TEXT NOT NULL,
    model TEXT,
    version TEXT NOT NULL,
    answers_json TEXT NOT NULL,
    judged_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_event_judgments_session_judged
    ON event_judgments (session_id, judged_at DESC);

CREATE INDEX IF NOT EXISTS idx_event_judgments_beat
    ON event_judgments (beat_id);

CREATE TABLE IF NOT EXISTS memory_embeddings (
    target_kind  TEXT NOT NULL,          -- 'event' | 'session_summary'
    target_id    TEXT NOT NULL,          -- agent_events.id | agent_sessions.id
    model        TEXT NOT NULL,
    dimensions   INTEGER NOT NULL,
    vector       BYTEA NOT NULL,          -- little-endian float32, dimensions * 4 bytes
    content_hash TEXT NOT NULL,          -- re-embed only when source text changes
    embedded_at  TEXT NOT NULL,
    PRIMARY KEY (target_kind, target_id)
);

CREATE INDEX IF NOT EXISTS idx_memory_embeddings_model
    ON memory_embeddings (model, dimensions);

CREATE TABLE IF NOT EXISTS session_melds (
    id TEXT PRIMARY KEY,
    project_key TEXT,
    artifact_kind TEXT NOT NULL DEFAULT 'meld',
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    provider TEXT NOT NULL,
    model TEXT NOT NULL,
    prompt_version TEXT NOT NULL,
    execution_mode TEXT NOT NULL,
    saved_from_preview INTEGER NOT NULL,
    metadata_json TEXT,
    created_at TEXT NOT NULL,
    CONSTRAINT ck_session_melds_ownership CHECK
        (artifact_kind IN ('meld', 'braid') AND (project_key IS NOT NULL OR artifact_kind = 'braid'))
);

CREATE TABLE IF NOT EXISTS session_meld_inputs (
    meld_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    input_order INTEGER NOT NULL,
    included_summary INTEGER NOT NULL,
    metadata_json TEXT,
    PRIMARY KEY (meld_id, session_id)
);

CREATE TABLE IF NOT EXISTS session_links (
    id TEXT PRIMARY KEY,
    parent_session_id TEXT NOT NULL,
    child_session_id TEXT NOT NULL,
    link_type TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE (parent_session_id, child_session_id, link_type)
);

CREATE INDEX IF NOT EXISTS idx_session_links_parent
    ON session_links (parent_session_id);

CREATE INDEX IF NOT EXISTS idx_session_links_child
    ON session_links (child_session_id);

-- Durable SSE ordering. Positions and generation survive restart/backup. Compact event-ID
-- anchors deliberately have no FK: deleting a payload must not recycle a cursor or its identity.
CREATE TABLE IF NOT EXISTS event_stream_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    generation TEXT NOT NULL,
    last_position BIGINT NOT NULL CHECK (last_position >= 0)
);
CREATE TABLE IF NOT EXISTS event_stream_positions (
    position BIGINT PRIMARY KEY CHECK (position > 0),
    event_id TEXT NOT NULL UNIQUE
);

-- Per-project broadcasts: a mutable live set (hazard, invariant, tentacle) every session should
-- see. Clearing is a soft delete so nothing vanishes without history. Timestamps are fixed-width
-- UTC text (millisecond precision), so plain text comparison orders them on both backends.
CREATE TABLE IF NOT EXISTS project_broadcasts (
    id TEXT PRIMARY KEY,
    project_scope TEXT NOT NULL,
    broadcast_key TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('hazard', 'invariant', 'tentacle')),
    message TEXT NOT NULL,
    severity TEXT NOT NULL CHECK (severity IN ('info', 'warn', 'blocker')),
    source TEXT NOT NULL,
    client_session_id TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    expires_at TEXT,
    ttl_explicit BOOLEAN,
    follow_up_at TEXT,
    cleared_at TEXT,
    cleared_by TEXT,
    clear_reason TEXT,
    opening_source TEXT,
    opening_client_session_id TEXT,
    clearing_source TEXT,
    clearing_client_session_id TEXT,
    closure_method TEXT
);
ALTER TABLE project_broadcasts ADD COLUMN IF NOT EXISTS ttl_explicit BOOLEAN;
ALTER TABLE project_broadcasts ADD COLUMN IF NOT EXISTS opening_source TEXT;
ALTER TABLE project_broadcasts ADD COLUMN IF NOT EXISTS opening_client_session_id TEXT;
ALTER TABLE project_broadcasts ADD COLUMN IF NOT EXISTS clearing_source TEXT;
ALTER TABLE project_broadcasts ADD COLUMN IF NOT EXISTS clearing_client_session_id TEXT;
ALTER TABLE project_broadcasts ADD COLUMN IF NOT EXISTS closure_method TEXT;

-- Upsert identity: at most one uncleared broadcast per (project, key); cleared rows are history.
CREATE UNIQUE INDEX IF NOT EXISTS ux_project_broadcasts_open_key
    ON project_broadcasts (project_scope, broadcast_key) WHERE cleared_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_project_broadcasts_kind_open
    ON project_broadcasts (kind, updated_at) WHERE cleared_at IS NULL;

-- Only explicitly branch-qualified new handoffs enter this narrow lookup.
CREATE TABLE IF NOT EXISTS branch_handoffs (
    event_id TEXT PRIMARY KEY REFERENCES agent_events(id) ON DELETE CASCADE,
    project_scope TEXT NOT NULL,
    branch TEXT NOT NULL,
    observed_key TEXT NOT NULL,
    stream_position BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_branch_handoffs_lookup
    ON branch_handoffs(project_scope, branch, observed_key DESC, stream_position DESC);
