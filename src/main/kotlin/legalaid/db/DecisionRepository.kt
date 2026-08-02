package legalaid.db

import legalaid.api.DecisionResponse
import legalaid.support.AppJson
import kotlinx.serialization.encodeToString
import java.time.Instant

/**
 * Persists immutable decision snapshots. Idempotency key is
 * (facts_hash, decision_date, policy_set_hash): the same applicant facts on the same date
 * against the same policy set collapse to a single row. A different policy set (e.g. after a
 * new import) produces a NEW row and never mutates the existing one.
 */
class DecisionRepository(private val db: Database) {

    fun now(): String = Instant.now().toString()

    fun insertOrGetExisting(response: DecisionResponse): DecisionResponse = synchronized(db.lock) {
        val existing = findByIdempotencyKey(
            response.factsHash, response.decisionDate, response.policySetHash,
        )
        if (existing != null) return existing

        val snapshot = AppJson.instance.encodeToString(response)
        db.connection.prepareStatement(
            """
            INSERT INTO decisions
                (decision_id, applicant_id, decision_date, facts_json, facts_hash,
                 policy_pack_ids, policy_set_hash, eligible, reason_code,
                 decisive_rule_id, decisive_pack_id, snapshot_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, response.decisionId)
            ps.setString(2, response.applicantId)
            ps.setString(3, response.decisionDate)
            ps.setString(4, AppJson.instance.encodeToString(response.facts))
            ps.setString(5, response.factsHash)
            ps.setString(6, response.policyPacks.joinToString(",") { it.packId })
            ps.setString(7, response.policySetHash)
            ps.setInt(8, if (response.eligible) 1 else 0)
            ps.setString(9, response.reasonCode)
            ps.setString(10, response.decisiveRule.ruleId)
            ps.setString(11, response.decisiveRule.packId)
            ps.setString(12, snapshot)
            ps.setString(13, response.createdAt)
            ps.executeUpdate()
        }
        // A concurrent writer may have won the UNIQUE race; re-read to return the winner.
        return findByIdempotencyKey(
            response.factsHash, response.decisionDate, response.policySetHash,
        ) ?: response
    }

    fun findById(decisionId: String): DecisionResponse? = synchronized(db.lock) {
        queryOne("SELECT snapshot_json FROM decisions WHERE decision_id = ?", decisionId)
    }

    fun findByIdempotencyKey(
        factsHash: String,
        decisionDate: String,
        policySetHash: String,
    ): DecisionResponse? {
        db.connection.prepareStatement(
            "SELECT snapshot_json FROM decisions " +
                "WHERE facts_hash = ? AND decision_date = ? AND policy_set_hash = ?"
        ).use { ps ->
            ps.setString(1, factsHash)
            ps.setString(2, decisionDate)
            ps.setString(3, policySetHash)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return AppJson.instance.decodeFromString(rs.getString("snapshot_json"))
            }
        }
    }

    fun history(applicantId: String): List<DecisionResponse> = synchronized(db.lock) {
        val out = mutableListOf<DecisionResponse>()
        db.connection.prepareStatement(
            "SELECT snapshot_json FROM decisions WHERE applicant_id = ? " +
                "ORDER BY decision_date, created_at, decision_id"
        ).use { ps ->
            ps.setString(1, applicantId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += AppJson.instance.decodeFromString<DecisionResponse>(rs.getString("snapshot_json"))
                }
            }
        }
        out
    }

    fun count(): Int = synchronized(db.lock) {
        db.connection.prepareStatement("SELECT COUNT(*) FROM decisions").use { ps ->
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    private fun queryOne(sql: String, arg: String): DecisionResponse? {
        db.connection.prepareStatement(sql).use { ps ->
            ps.setString(1, arg)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return AppJson.instance.decodeFromString(rs.getString("snapshot_json"))
            }
        }
    }
}
