CREATE TABLE IF NOT EXISTS session_state (
  session_id TEXT PRIMARY KEY,
  state_json TEXT NOT NULL,
  expires_at INTEGER NOT NULL
);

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

CREATE TABLE IF NOT EXISTS peer_candidates (
  session_id TEXT NOT NULL,
  role TEXT NOT NULL,
  peer_id TEXT NOT NULL DEFAULT '',
  candidates_json TEXT NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (session_id, role, peer_id)
);

CREATE TABLE IF NOT EXISTS session_signals (
  session_id TEXT NOT NULL,
  role TEXT NOT NULL,
  peer_id TEXT NOT NULL DEFAULT '',
  ready_at INTEGER NOT NULL,
  punch_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (session_id, role, peer_id)
);
