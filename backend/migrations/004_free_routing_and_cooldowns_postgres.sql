ALTER TABLE quota_reservations
  ADD COLUMN IF NOT EXISTS source_id TEXT;

ALTER TABLE quota_reservations
  ADD COLUMN IF NOT EXISTS resolved_model_id TEXT;

ALTER TABLE quota_reservations
  ADD COLUMN IF NOT EXISTS billing_tier TEXT NOT NULL DEFAULT 'UNKNOWN'
    CHECK (billing_tier IN ('FREE', 'PAID', 'UNKNOWN'));

ALTER TABLE quota_reservations
  ADD COLUMN IF NOT EXISTS billing_mode TEXT NOT NULL DEFAULT 'UNKNOWN'
    CHECK (billing_mode IN ('FREE_ONLY', 'ALLOW_PAID', 'UNKNOWN'));

ALTER TABLE messages
  ADD COLUMN IF NOT EXISTS source_id TEXT;

ALTER TABLE messages
  ADD COLUMN IF NOT EXISTS billing_tier TEXT NOT NULL DEFAULT 'UNKNOWN'
    CHECK (billing_tier IN ('FREE', 'PAID', 'UNKNOWN'));

CREATE TABLE IF NOT EXISTS upstream_source_state (
  scope_key TEXT PRIMARY KEY,
  source_id TEXT NOT NULL,
  model_id TEXT,
  availability_state TEXT NOT NULL CHECK (
    availability_state IN ('AVAILABLE', 'COOLDOWN', 'DAILY_EXHAUSTED', 'BILLING_BLOCKED')
  ),
  cooldown_until_epoch_ms BIGINT,
  cooldown_reason TEXT,
  daily_requests_remaining INTEGER,
  daily_window_day_utc TEXT,
  billing_blocked BOOLEAN NOT NULL DEFAULT FALSE,
  last_http_status INTEGER,
  updated_at BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_upstream_source_state_source
  ON upstream_source_state(source_id, availability_state);

CREATE INDEX IF NOT EXISTS idx_upstream_source_state_cooldown
  ON upstream_source_state(cooldown_until_epoch_ms);
