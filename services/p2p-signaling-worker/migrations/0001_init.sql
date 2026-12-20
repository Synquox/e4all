-- Reference SQLite schema for e4all P2P-Signaling Durable Object (SignalingSession).
-- Applied automatically by SignalingSession constructor in src/index.js.
-- Wrangler registers the SQLite storage backend via [[migrations]] new_sqlite_classes = ["SignalingSession"].

CREATE TABLE IF NOT EXISTS candidates (
  session_id TEXT NOT NULL,
  role TEXT NOT NULL,
  peer_id TEXT NOT NULL DEFAULT '',
  type TEXT NOT NULL,
  host TEXT NOT NULL,
  port INTEGER NOT NULL,
  ts INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (session_id, role, peer_id, type, host, port)
);

CREATE INDEX IF NOT EXISTS idx_candidates_expires_at ON candidates(expires_at);

CREATE TABLE IF NOT EXISTS session_signals (
  session_id TEXT NOT NULL,
  role TEXT NOT NULL,
  peer_id TEXT NOT NULL DEFAULT '',
  ready_at INTEGER NOT NULL,
  punch_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (session_id, role, peer_id)
);

CREATE TABLE IF NOT EXISTS rate_limits (
  bucket TEXT PRIMARY KEY,
  count INTEGER NOT NULL,
  reset_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rate_limits_reset_at ON rate_limits(reset_at);
