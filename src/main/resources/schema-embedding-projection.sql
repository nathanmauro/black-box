-- The optional event projection owns only progress and retry references, never archive content.
CREATE TABLE IF NOT EXISTS memory_embedding_windows (
  generation TEXT NOT NULL,
  start_position BIGINT NOT NULL,
  after_position BIGINT NOT NULL,
  end_position BIGINT,
  provider_retry_at BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (generation, start_position),
  CHECK (
    after_position >= start_position
    AND (
      end_position IS NULL
      OR end_position >= after_position
    )
  )
);

CREATE TABLE IF NOT EXISTS memory_embedding_retries (
  generation TEXT NOT NULL,
  position BIGINT NOT NULL,
  event_id TEXT NOT NULL,
  attempts INTEGER NOT NULL CHECK (attempts BETWEEN 1 AND 5),
  retry_at BIGINT NOT NULL,
  PRIMARY KEY (generation, position)
);

CREATE INDEX IF NOT EXISTS idx_memory_embedding_retries_due ON memory_embedding_retries (generation, retry_at, position)
WHERE
  attempts < 5;
