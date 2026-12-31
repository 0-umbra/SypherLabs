ALTER TABLE guest_sessions
  ADD COLUMN IF NOT EXISTS network_signal_hash TEXT;

CREATE INDEX IF NOT EXISTS idx_guest_sessions_signal_created
  ON guest_sessions(network_signal_hash, created_at);

CREATE TABLE IF NOT EXISTS guest_issuance_ledger (
  signal_hash TEXT NOT NULL,
  window_type TEXT NOT NULL CHECK (window_type IN ('hour', 'day')),
  window_key TEXT NOT NULL,
  issuance_count INTEGER NOT NULL DEFAULT 0,
  updated_at BIGINT NOT NULL,
  PRIMARY KEY (signal_hash, window_type, window_key)
);

CREATE INDEX IF NOT EXISTS idx_guest_issuance_updated
  ON guest_issuance_ledger(updated_at);
