package legalaid.db

import legalaid.api.ReviewResponse
import legalaid.support.AppJson
import kotlinx.serialization.encodeToString

/**
 * Persists reviews of prior decisions. Reviews never rewrite original decision snapshots; they
 * are idempotent on (original decision, facts_hash, decision_date, policy_set_hash) so replaying
 * the same review returns the same row while distinct fact/policy versions coexist.
 */
class ReviewRepository(private val db: Database) {

    fun insertOrGetExisting(response: ReviewResponse): ReviewResponse = synchronized(db.lock) {
        val existing = findByIdempotencyKey(
            response.original.decisionId,
            response.factVersion.factsHash,
            response.decisionDate,
            response.policyVersion.policySetHash,
        )
        if (existing != null) return existing

        val json = AppJson.instance.encodeToString(response)
        db.connection.prepareStatement(
            """
            INSERT INTO reviews
                (review_id, original_decision_id, decision_date, facts_json, facts_hash,
                 policy_pack_ids, policy_set_hash, eligible, reason_code, review_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, response.reviewId)
            ps.setString(2, response.original.decisionId)
            ps.setString(3, response.decisionDate)
            ps.setString(4, AppJson.instance.encodeToString(response.factVersion.facts))
            ps.setString(5, response.factVersion.factsHash)
            ps.setString(6, response.policyVersion.packs.joinToString(",") { it.packId })
            ps.setString(7, response.policyVersion.policySetHash)
            ps.setInt(8, if (response.eligible) 1 else 0)
            ps.setString(9, response.reasonCode)
            ps.setString(10, json)
            ps.setString(11, response.createdAt)
            ps.executeUpdate()
        }
        return findByIdempotencyKey(
            response.original.decisionId,
            response.factVersion.factsHash,
            response.decisionDate,
            response.policyVersion.policySetHash,
        ) ?: response
    }

    fun findById(reviewId: String): ReviewResponse? = synchronized(db.lock) {
        db.connection.prepareStatement("SELECT review_json FROM reviews WHERE review_id = ?").use { ps ->
            ps.setString(1, reviewId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return AppJson.instance.decodeFromString(rs.getString("review_json"))
            }
        }
    }

    fun findByIdempotencyKey(
        originalDecisionId: String,
        factsHash: String,
        decisionDate: String,
        policySetHash: String,
    ): ReviewResponse? {
        db.connection.prepareStatement(
            "SELECT review_json FROM reviews " +
                "WHERE original_decision_id = ? AND facts_hash = ? AND decision_date = ? AND policy_set_hash = ?"
        ).use { ps ->
            ps.setString(1, originalDecisionId)
            ps.setString(2, factsHash)
            ps.setString(3, decisionDate)
            ps.setString(4, policySetHash)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return AppJson.instance.decodeFromString(rs.getString("review_json"))
            }
        }
    }

    fun findByOriginal(originalDecisionId: String): List<ReviewResponse> = synchronized(db.lock) {
        val out = mutableListOf<ReviewResponse>()
        db.connection.prepareStatement(
            "SELECT review_json FROM reviews WHERE original_decision_id = ? ORDER BY created_at, review_id"
        ).use { ps ->
            ps.setString(1, originalDecisionId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += AppJson.instance.decodeFromString<ReviewResponse>(rs.getString("review_json"))
                }
            }
        }
        out
    }

    fun count(): Int = synchronized(db.lock) {
        db.connection.prepareStatement("SELECT COUNT(*) FROM reviews").use { ps ->
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }
}
