-- Loaded by the recorder after legacy SQLite sessions acquire the spawned_by column.
CREATE INDEX IF NOT EXISTS idx_agent_sessions_spawned_recovery ON agent_sessions (id)
WHERE
  spawned_by IS NOT NULL;

CREATE TABLE IF NOT EXISTS lineage_recovery_cursor (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  after_child_id TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS lineage_recovery_failures (
  child_session_id TEXT PRIMARY KEY,
  attempts INTEGER NOT NULL CHECK (attempts BETWEEN 1 AND 5),
  last_failed_at TEXT NOT NULL
);
