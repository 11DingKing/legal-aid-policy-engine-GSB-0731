package legalaid.db

import legalaid.api.ReviewResponse
import legalaid.support.AppJson

class ReviewRepository(private val db: Database) {

    /**
     * Insert the review, or return the previously stored one when the same original
     * decision was already reviewed under the same fact version, date and policy set.
     */
    fun insertOrGetExisting(review: ReviewResponse): ReviewResponse = synchronized(db.lock) {
        db.connection.prepareStatement(
            "INSERT OR IGNORE INTO reviews(" +
                "review_id, original_decision_id, decision_date, facts_json, facts_hash, " +
                "policy_pack_ids, policy_set_hash, eligible, reason_code, review_json, created_at" +
                ") VALUES (?,?,?,?,?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, review.reviewId)
            ps.setString(2, review.original.decisionId)
            ps.setString(3, review.decisionDate)
            ps.setString(4, AppJson.instance.encodeToString(legalaid.model.ApplicantFacts.serializer(), review.factVersion.facts))
            ps.setString(5, review.factVersion.factsHash)
            ps.setString(6, review.policyVersion.packs.joinToString(",") { it.packId })
            ps.setString(7, review.policyVersion.policySetHash)
            ps.setInt(8, if (review.eligible) 1 else 0)
            ps.setString(9, review.reasonCode)
            ps.setString(10, AppJson.instance.encodeToString(ReviewResponse.serializer(), review))
            ps.setString(11, review.createdAt)
            ps.executeUpdate()
        }
        findById(review.reviewId)
            ?: findByIdempotencyKey(
                review.original.decisionId, review.factVersion.factsHash,
                review.decisionDate, review.policyVersion.policySetHash,
            )
            ?: review
    }

    fun findById(reviewId: String): ReviewResponse? = synchronized(db.lock) {
        db.connection.prepareStatement("SELECT review_json FROM reviews WHERE review_id = ?").use { ps ->
            ps.setString(1, reviewId)
            val rs = ps.executeQuery()
            if (!rs.next()) return null
            AppJson.instance.decodeFromString(ReviewResponse.serializer(), rs.getString(1))
        }
    }

    fun findByIdempotencyKey(
        originalDecisionId: String, factsHash: String, date: String, policySetHash: String,
    ): ReviewResponse? = synchronized(db.lock) {
        db.connection.prepareStatement(
            "SELECT review_json FROM reviews WHERE original_decision_id = ? AND facts_hash = ? " +
                "AND decision_date = ? AND policy_set_hash = ?"
        ).use { ps ->
            ps.setString(1, originalDecisionId)
            ps.setString(2, factsHash)
            ps.setString(3, date)
            ps.setString(4, policySetHash)
            val rs = ps.executeQuery()
            if (!rs.next()) return null
            AppJson.instance.decodeFromString(ReviewResponse.serializer(), rs.getString(1))
        }
    }

    /** Deterministic order: by creation time, then review id. */
    fun findByOriginal(originalDecisionId: String): List<ReviewResponse> = synchronized(db.lock) {
        db.connection.prepareStatement(
            "SELECT review_json FROM reviews WHERE original_decision_id = ? ORDER BY created_at, review_id"
        ).use { ps ->
            ps.setString(1, originalDecisionId)
            val rs = ps.executeQuery()
            val out = mutableListOf<ReviewResponse>()
            while (rs.next()) {
                out += AppJson.instance.decodeFromString(ReviewResponse.serializer(), rs.getString(1))
            }
            out
        }
    }

    fun count(): Int = synchronized(db.lock) {
        db.connection.createStatement().use { st ->
            val rs = st.executeQuery("SELECT COUNT(*) FROM reviews")
            if (rs.next()) rs.getInt(1) else 0
        }
    }
}
