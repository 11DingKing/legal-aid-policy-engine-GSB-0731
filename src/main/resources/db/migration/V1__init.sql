CREATE TABLE IF NOT EXISTS schema_migrations (
    version     INTEGER PRIMARY KEY,
    applied_at  TEXT NOT NULL
);

-- Policy packs are immutable once imported: a pack_id may never be updated in place.
-- Re-importing byte-identical content is an idempotent no-op, while diverging content
-- for an existing pack_id is rejected with a conflict so historical snapshots never drift.
CREATE TABLE IF NOT EXISTS policy_packs (
    pack_id        TEXT PRIMARY KEY,
    level          TEXT NOT NULL CHECK (level IN ('NATIONAL', 'LOCAL')),
    jurisdiction   TEXT,
    effective_from TEXT NOT NULL,
    effective_to   TEXT,
    precedence     INTEGER NOT NULL,
    supersedes     TEXT,
    content_json   TEXT NOT NULL,
    content_hash   TEXT NOT NULL,
    imported_at    TEXT NOT NULL
);

-- Decisions are immutable snapshots. The same facts on the same date evaluated against
-- the same policy set yield the same row (idempotent replay). A policy import that
-- changes the active set produces a NEW row and never touches old ones.
CREATE TABLE IF NOT EXISTS decisions (
    decision_id       TEXT PRIMARY KEY,
    applicant_id      TEXT NOT NULL,
    decision_date     TEXT NOT NULL,
    facts_json        TEXT NOT NULL,
    facts_hash        TEXT NOT NULL,
    policy_pack_ids   TEXT NOT NULL,
    policy_set_hash   TEXT NOT NULL,
    eligible          INTEGER NOT NULL CHECK (eligible IN (0, 1)),
    reason_code       TEXT NOT NULL,
    decisive_rule_id  TEXT NOT NULL,
    decisive_pack_id  TEXT NOT NULL,
    snapshot_json     TEXT NOT NULL,
    created_at        TEXT NOT NULL,
    UNIQUE (facts_hash, decision_date, policy_set_hash)
);

CREATE INDEX IF NOT EXISTS idx_decisions_applicant ON decisions (applicant_id, decision_date);
