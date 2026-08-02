-- Reviews re-examine an original decision under a corrected fact version and/or a
-- backfilled policy set. They live in their own table: original decision snapshots are
-- never rewritten. Idempotent on (original decision, fact version, date, policy set).
CREATE TABLE IF NOT EXISTS reviews (
    review_id             TEXT PRIMARY KEY,
    original_decision_id  TEXT NOT NULL,
    decision_date         TEXT NOT NULL,
    facts_json            TEXT NOT NULL,
    facts_hash            TEXT NOT NULL,
    policy_pack_ids       TEXT NOT NULL,
    policy_set_hash       TEXT NOT NULL,
    eligible              INTEGER NOT NULL CHECK (eligible IN (0, 1)),
    reason_code           TEXT NOT NULL,
    review_json           TEXT NOT NULL,
    created_at            TEXT NOT NULL,
    UNIQUE (original_decision_id, facts_hash, decision_date, policy_set_hash)
);

CREATE INDEX IF NOT EXISTS idx_reviews_original ON reviews (original_decision_id, created_at);
