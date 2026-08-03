package org.legalaid.db

object Schema {

    const val VERSION_TABLE = "schema_version"

    data class Migration(val version: Int, val description: String, val statements: List<String>)

    val MIGRATIONS: List<Migration> = listOf(
        Migration(
            version = 1,
            description = "Initial policy and decision schema",
            statements = listOf(
                """CREATE TABLE policy_pack (
                    id TEXT NOT NULL,
                    version INTEGER NOT NULL,
                    scope TEXT NOT NULL,
                    jurisdiction TEXT,
                    precedence INTEGER NOT NULL,
                    effective_from TEXT NOT NULL,
                    effective_to TEXT,
                    succeeds TEXT,
                    imported_at TEXT NOT NULL,
                    content_hash TEXT NOT NULL,
                    PRIMARY KEY (id, version)
                )""",
                """CREATE TABLE rule (
                    id TEXT NOT NULL,
                    policy_pack_id TEXT NOT NULL,
                    policy_pack_version INTEGER NOT NULL,
                    rule_type TEXT NOT NULL,
                    parameters_json TEXT NOT NULL,
                    PRIMARY KEY (id, policy_pack_id, policy_pack_version),
                    FOREIGN KEY (policy_pack_id, policy_pack_version)
                        REFERENCES policy_pack(id, version)
                        ON DELETE CASCADE
                )""",
                """CREATE TABLE decision_snapshot (
                    snapshot_id TEXT PRIMARY KEY,
                    application_id TEXT NOT NULL,
                    decision_date TEXT NOT NULL,
                    facts_hash TEXT NOT NULL,
                    policy_hash TEXT NOT NULL,
                    facts_json TEXT NOT NULL,
                    result TEXT NOT NULL,
                    reason_code TEXT NOT NULL,
                    policy_versions_json TEXT NOT NULL,
                    trace_json TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    UNIQUE(application_id, decision_date, facts_hash, policy_hash)
                )""",
                "CREATE INDEX idx_snapshot_app_date ON decision_snapshot(application_id, decision_date)",
                "CREATE INDEX idx_snapshot_app ON decision_snapshot(application_id)",
                "CREATE INDEX idx_rule_pack ON rule(policy_pack_id, policy_pack_version)",
                "CREATE INDEX idx_pack_effective ON policy_pack(effective_from, effective_to)"
            )
        ),
        Migration(
            version = 2,
            description = "Review records for fact correction and policy backfill",
            statements = listOf(
                """CREATE TABLE review (
                    review_id TEXT PRIMARY KEY,
                    original_snapshot_id TEXT NOT NULL,
                    application_id TEXT NOT NULL,
                    original_decision_date TEXT NOT NULL,
                    review_date TEXT NOT NULL,
                    fact_version_hash TEXT NOT NULL,
                    policy_version_hash TEXT NOT NULL,
                    fact_corrected INTEGER NOT NULL,
                    policy_backfilled INTEGER NOT NULL,
                    corrected_facts_json TEXT,
                    original_result TEXT NOT NULL,
                    original_reason_code TEXT NOT NULL,
                    review_result TEXT NOT NULL,
                    review_reason_code TEXT NOT NULL,
                    field_diffs_json TEXT NOT NULL,
                    reason_code_changes_json TEXT NOT NULL,
                    review_trace_json TEXT NOT NULL,
                    review_policy_versions_json TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    UNIQUE(original_snapshot_id, review_date, fact_version_hash, policy_version_hash),
                    FOREIGN KEY (original_snapshot_id) REFERENCES decision_snapshot(snapshot_id)
                )""",
                "CREATE INDEX idx_review_app ON review(application_id)",
                "CREATE INDEX idx_review_original ON review(original_snapshot_id)"
            )
        )
    )
}
