-- Reference SQLite schema for e4all Invite-Code Durable Object (InviteStore).
-- Applied automatically by InviteStore constructor in src/index.js.
-- Wrangler registers the SQLite storage backend via [[migrations]] new_sqlite_classes = ["InviteStore"].

CREATE TABLE IF NOT EXISTS invites (
  code TEXT PRIMARY KEY,
  invite TEXT NOT NULL,
  session_id TEXT,
  delete_token_hash TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_invites_expires_at ON invites(expires_at);

CREATE TABLE IF NOT EXISTS rate_limits (
  bucket TEXT PRIMARY KEY,
  count INTEGER NOT NULL,
  reset_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_rate_limits_reset_at ON rate_limits(reset_at);
