CREATE TABLE IF NOT EXISTS upstream_source_state (
  scope_key TEXT PRIMARY KEY,
  source_id TEXT NOT NULL,
  model_id TEXT,
  availability_state TEXT NOT NULL CHECK (
    availability_state IN ('AVAILABLE', 'COOLDOWN', 'DAILY_EXHAUSTED', 'BILLING_BLOCKED')
  ),
  cooldown_until_epoch_ms INTEGER,
  cooldown_reason TEXT,
  daily_requests_remaining INTEGER,
  daily_window_day_utc TEXT,
  billing_blocked INTEGER NOT NULL DEFAULT 0,
  last_http_status INTEGER,
  updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_upstream_source_state_source
  ON upstream_source_state(source_id, availability_state);

CREATE INDEX IF NOT EXISTS idx_upstream_source_state_cooldown
  ON upstream_source_state(cooldown_until_epoch_ms);
