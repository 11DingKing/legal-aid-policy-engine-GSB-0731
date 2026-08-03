package org.legalaid.review

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.legalaid.db.Database
import org.legalaid.domain.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class ReviewStore(private val db: Database) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

    fun save(review: ReviewResult): ReviewResult {
        val correctedFactsJson: String? = if (review.factCorrected) {
            review.fieldDiffs.associate { it.field to it.after }.let { json.encodeToString(it) }
        } else null

        db.transaction { conn ->
            conn.prepareStatement(
                """INSERT OR IGNORE INTO review
                   (review_id, original_snapshot_id, application_id, original_decision_date, review_date,
                    fact_version_hash, policy_version_hash, fact_corrected, policy_backfilled,
                    corrected_facts_json, original_result, original_reason_code,
                    review_result, review_reason_code, field_diffs_json,
                    reason_code_changes_json, review_trace_json, review_policy_versions_json, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            ).use { ps ->
                ps.setString(1, review.reviewId)
                ps.setString(2, review.originalSnapshotId)
                ps.setString(3, review.applicationId)
                ps.setString(4, review.originalDecisionDate)
                ps.setString(5, review.reviewDate)
                ps.setString(6, review.factVersionHash)
                ps.setString(7, review.policyVersionHash)
                ps.setInt(8, if (review.factCorrected) 1 else 0)
                ps.setInt(9, if (review.policyBackfilled) 1 else 0)
                ps.setString(10, correctedFactsJson)
                ps.setString(11, review.originalResult.name)
                ps.setString(12, review.originalReasonCode.name)
                ps.setString(13, review.reviewResult.name)
                ps.setString(14, review.reviewReasonCode.name)
                ps.setString(15, json.encodeToString(review.fieldDiffs))
                ps.setString(16, json.encodeToString(review.reasonCodeChanges))
                ps.setString(17, json.encodeToString(review.reviewTrace))
                ps.setString(18, json.encodeToString(review.reviewPolicyVersions))
                ps.setString(19, review.createdAt)
                ps.executeUpdate()
            }
        }
        return getById(review.reviewId) ?: review
    }

    fun getById(reviewId: String): ReviewResult? {
        return db.query { conn ->
            conn.prepareStatement("SELECT * FROM review WHERE review_id = ?").use { ps ->
                ps.setString(1, reviewId)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rowToReview(rs) else null
                }
            }
        }
    }

    fun listByApplication(applicationId: String): List<ReviewResult> {
        return db.query { conn ->
            conn.prepareStatement(
                "SELECT * FROM review WHERE application_id = ? ORDER BY review_date DESC, created_at DESC"
            ).use { ps ->
                ps.setString(1, applicationId)
                ps.executeQuery().use { rs ->
                    val list = mutableListOf<ReviewResult>()
                    while (rs.next()) list += rowToReview(rs)
                    list
                }
            }
        }
    }

    fun findReview(
        originalSnapshotId: String,
        reviewDate: String,
        factVersionHash: String,
        policyVersionHash: String
    ): ReviewResult? {
        return db.query { conn ->
            conn.prepareStatement(
                """SELECT * FROM review
                   WHERE original_snapshot_id = ? AND review_date = ?
                     AND fact_version_hash = ? AND policy_version_hash = ?"""
            ).use { ps ->
                ps.setString(1, originalSnapshotId)
                ps.setString(2, reviewDate)
                ps.setString(3, factVersionHash)
                ps.setString(4, policyVersionHash)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rowToReview(rs) else null
                }
            }
        }
    }

    private fun rowToReview(rs: java.sql.ResultSet): ReviewResult {
        val trace = json.decodeFromString<List<TraceEntry>>(rs.getString("review_trace_json"))
        val replayChain = trace.map {
            ReplayStep(
                step = it.step,
                ruleId = it.ruleId,
                policyPackId = it.policyPackId,
                policyPackVersion = it.policyPackVersion,
                scope = it.scope,
                precedence = it.precedence,
                conclusion = it.conclusion,
                reasonCode = it.reasonCode,
                factFields = it.factFields,
                explanation = it.explanation
            )
        }
        return ReviewResult(
            reviewId = rs.getString("review_id"),
            originalSnapshotId = rs.getString("original_snapshot_id"),
            applicationId = rs.getString("application_id"),
            reviewDate = rs.getString("review_date"),
            originalDecisionDate = rs.getString("original_decision_date"),
            factCorrected = rs.getInt("fact_corrected") == 1,
            policyBackfilled = rs.getInt("policy_backfilled") == 1,
            factVersionHash = rs.getString("fact_version_hash"),
            policyVersionHash = rs.getString("policy_version_hash"),
            originalResult = DecisionResult.valueOf(rs.getString("original_result")),
            originalReasonCode = ReasonCode.valueOf(rs.getString("original_reason_code")),
            reviewResult = DecisionResult.valueOf(rs.getString("review_result")),
            reviewReasonCode = ReasonCode.valueOf(rs.getString("review_reason_code")),
            fieldDiffs = json.decodeFromString(rs.getString("field_diffs_json")),
            reasonCodeChanges = json.decodeFromString(rs.getString("reason_code_changes_json")),
            reviewTrace = trace,
            reviewPolicyVersions = json.decodeFromString(rs.getString("review_policy_versions_json")),
            replayChain = replayChain,
            createdAt = rs.getString("created_at")
        )
    }

    companion object {
        fun generateReviewId(
            originalSnapshotId: String,
            reviewDate: String,
            factVersionHash: String,
            policyVersionHash: String
        ): String {
            val uuid = UUID.nameUUIDFromBytes(
                "$originalSnapshotId|$reviewDate|$factVersionHash|$policyVersionHash".toByteArray()
            )
            return "REV-" + uuid.toString().take(8).uppercase()
        }

        fun factHash(facts: ApplicantFacts, reviewDate: String): String {
            val canonical = Json { encodeDefaults = true }
                .encodeToString(facts) + "|" + reviewDate
            return sha256(canonical)
        }

        fun policyHash(versions: List<PolicyVersionRef>): String {
            val canonical = versions.sortedBy { it.policyPackId }
                .joinToString("|") { "${it.policyPackId}:${it.version}:${it.contentHash}" }
            return sha256(canonical)
        }

        private fun sha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun nowIso(): String = Instant.now().toString()
    }
}
