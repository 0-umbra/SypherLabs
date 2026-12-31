CREATE TABLE IF NOT EXISTS quota_reservations (
  id TEXT PRIMARY KEY,
  primary_subject_key TEXT NOT NULL,
  secondary_subject_key TEXT,
  day_utc TEXT NOT NULL,
  reserved_requests INTEGER NOT NULL DEFAULT 1,
  reserved_tokens INTEGER NOT NULL,
  actual_tokens INTEGER,
  status TEXT NOT NULL CHECK (status IN ('RESERVED', 'FINALIZED', 'REFUNDED')),
  outcome_reason TEXT,
  created_at INTEGER NOT NULL,
  finalized_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_quota_reservations_status_created
  ON quota_reservations(status, created_at);

CREATE INDEX IF NOT EXISTS idx_quota_reservations_subject_day
  ON quota_reservations(primary_subject_key, day_utc);
