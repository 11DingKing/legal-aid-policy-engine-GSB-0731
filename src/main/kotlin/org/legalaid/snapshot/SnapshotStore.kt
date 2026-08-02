package org.legalaid.snapshot

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.legalaid.db.Database
import org.legalaid.domain.ApplicantFacts
import org.legalaid.domain.DecisionResult
import org.legalaid.domain.DecisionSnapshot
import org.legalaid.domain.PolicyVersionRef
import org.legalaid.domain.TraceEntry
import org.legalaid.engine.DecisionOutcome
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

class SnapshotStore(private val db: Database) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

    fun save(
        facts: ApplicantFacts,
        decisionDate: String,
        outcome: DecisionOutcome
    ): DecisionSnapshot {
        val factsHash = sha256(json.encodeToString(facts) + "|" + decisionDate)
        val policyHash = computePolicyHash(outcome.policyVersions)
        val snapshotId = "SNAP-" + UUID.nameUUIDFromBytes(
            (facts.applicationId + "|" + decisionDate + "|" + factsHash + "|" + policyHash).toByteArray()
        ).toString().take(8).uppercase()

        val snapshot = DecisionSnapshot(
            snapshotId = snapshotId,
            applicationId = facts.applicationId,
            decisionDate = decisionDate,
            facts = facts,
            result = outcome.result,
            reasonCode = outcome.reasonCode,
            policyVersions = outcome.policyVersions,
            trace = outcome.trace,
            createdAt = Instant.now().toString()
        )

        db.transaction { conn ->
            conn.prepareStatement(
                """INSERT OR IGNORE INTO decision_snapshot
                   (snapshot_id, application_id, decision_date, facts_hash, policy_hash,
                    facts_json, result, reason_code, policy_versions_json, trace_json, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            ).use { ps ->
                ps.setString(1, snapshot.snapshotId)
                ps.setString(2, snapshot.applicationId)
                ps.setString(3, snapshot.decisionDate)
                ps.setString(4, factsHash)
                ps.setString(5, policyHash)
                ps.setString(6, json.encodeToString(snapshot.facts))
                ps.setString(7, snapshot.result.name)
                ps.setString(8, snapshot.reasonCode.name)
                ps.setString(9, json.encodeToString(snapshot.policyVersions))
                ps.setString(10, json.encodeToString(snapshot.trace))
                ps.setString(11, snapshot.createdAt)
                ps.executeUpdate()
            }
        }

        return getById(snapshotId) ?: snapshot
    }

    fun getById(snapshotId: String): DecisionSnapshot? {
        return db.query { conn ->
            conn.prepareStatement(
                "SELECT * FROM decision_snapshot WHERE snapshot_id = ?"
            ).use { ps ->
                ps.setString(1, snapshotId)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rowToSnapshot(rs) else null
                }
            }
        }
    }

    fun listByApplication(applicationId: String): List<DecisionSnapshot> {
        return db.query { conn ->
            conn.prepareStatement(
                "SELECT * FROM decision_snapshot WHERE application_id = ? ORDER BY decision_date DESC, created_at DESC"
            ).use { ps ->
                ps.setString(1, applicationId)
                ps.executeQuery().use { rs ->
                    val list = mutableListOf<DecisionSnapshot>()
                    while (rs.next()) list += rowToSnapshot(rs)
                    list
                }
            }
        }
    }

    fun findSnapshot(
        applicationId: String,
        decisionDate: String,
        facts: ApplicantFacts,
        policyVersions: List<PolicyVersionRef>
    ): DecisionSnapshot? {
        val factsHash = sha256(json.encodeToString(facts) + "|" + decisionDate)
        val policyHash = computePolicyHash(policyVersions)
        return db.query { conn ->
            conn.prepareStatement(
                """SELECT * FROM decision_snapshot
                   WHERE application_id = ? AND decision_date = ? AND facts_hash = ? AND policy_hash = ?"""
            ).use { ps ->
                ps.setString(1, applicationId)
                ps.setString(2, decisionDate)
                ps.setString(3, factsHash)
                ps.setString(4, policyHash)
                ps.executeQuery().use { rs ->
                    if (rs.next()) rowToSnapshot(rs) else null
                }
            }
        }
    }

    private fun rowToSnapshot(rs: java.sql.ResultSet): DecisionSnapshot {
        return DecisionSnapshot(
            snapshotId = rs.getString("snapshot_id"),
            applicationId = rs.getString("application_id"),
            decisionDate = rs.getString("decision_date"),
            facts = json.decodeFromString<ApplicantFacts>(rs.getString("facts_json")),
            result = DecisionResult.valueOf(rs.getString("result")),
            reasonCode = org.legalaid.domain.ReasonCode.valueOf(rs.getString("reason_code")),
            policyVersions = json.decodeFromString<List<PolicyVersionRef>>(rs.getString("policy_versions_json")),
            trace = json.decodeFromString<List<TraceEntry>>(rs.getString("trace_json")),
            createdAt = rs.getString("created_at")
        )
    }

    private fun computePolicyHash(versions: List<PolicyVersionRef>): String {
        val canonical = versions.sortedBy { it.policyPackId }
            .joinToString("|") { "${it.policyPackId}:${it.version}:${it.contentHash}" }
        return sha256(canonical)
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
