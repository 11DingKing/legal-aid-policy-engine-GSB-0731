package legalaid.db

import legalaid.api.DecisionResponse
import legalaid.support.AppJson
import java.time.Instant

class DecisionRepository(private val db: Database) {

    /**
     * Insert the snapshot, or — if the same facts were already decided on the same date
     * against the same policy set — return the previously stored snapshot unchanged.
     * The UNIQUE constraint makes concurrent identical requests collapse to one row.
     */
    fun insertOrGetExisting(snapshot: DecisionResponse): DecisionResponse = synchronized(db.lock) {
        db.connection.prepareStatement(
            "INSERT OR IGNORE INTO decisions(" +
                "decision_id, applicant_id, decision_date, facts_json, facts_hash, " +
                "policy_pack_ids, policy_set_hash, eligible, reason_code, " +
                "decisive_rule_id, decisive_pack_id, snapshot_json, created_at" +
                ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, snapshot.decisionId)
            ps.setString(2, snapshot.applicantId)
            ps.setString(3, snapshot.decisionDate)
            ps.setString(4, AppJson.instance.encodeToString(legalaid.model.ApplicantFacts.serializer(), snapshot.facts))
            ps.setString(5, snapshot.factsHash)
            ps.setString(6, snapshot.policyPacks.joinToString(",") { it.packId })
            ps.setString(7, snapshot.policySetHash)
            ps.setInt(8, if (snapshot.eligible) 1 else 0)
            ps.setString(9, snapshot.reasonCode)
            ps.setString(10, snapshot.decisiveRule.ruleId)
            ps.setString(11, snapshot.decisiveRule.packId)
            ps.setString(12, AppJson.instance.encodeToString(DecisionResponse.serializer(), snapshot))
            ps.setString(13, snapshot.createdAt)
            ps.executeUpdate()
        }
        findById(snapshot.decisionId)
            ?: findByIdempotencyKey(snapshot.factsHash, snapshot.decisionDate, snapshot.policySetHash)
            ?: snapshot
    }

    fun findById(decisionId: String): DecisionResponse? = synchronized(db.lock) {
        queryOne("SELECT snapshot_json FROM decisions WHERE decision_id = ?", decisionId)
    }

    fun findByIdempotencyKey(factsHash: String, date: String, policySetHash: String): DecisionResponse? =
        synchronized(db.lock) {
            db.connection.prepareStatement(
                "SELECT snapshot_json FROM decisions WHERE facts_hash = ? AND decision_date = ? AND policy_set_hash = ?"
            ).use { ps ->
                ps.setString(1, factsHash)
                ps.setString(2, date)
                ps.setString(3, policySetHash)
                val rs = ps.executeQuery()
                if (!rs.next()) return null
                AppJson.instance.decodeFromString(DecisionResponse.serializer(), rs.getString(1))
            }
        }

    fun history(applicantId: String): List<DecisionResponse> = synchronized(db.lock) {
        db.connection.prepareStatement(
            "SELECT snapshot_json FROM decisions WHERE applicant_id = ? ORDER BY decision_date, created_at"
        ).use { ps ->
            ps.setString(1, applicantId)
            val rs = ps.executeQuery()
            val out = mutableListOf<DecisionResponse>()
            while (rs.next()) {
                out += AppJson.instance.decodeFromString(DecisionResponse.serializer(), rs.getString(1))
            }
            out
        }
    }

    fun count(): Int = synchronized(db.lock) {
        db.connection.createStatement().use { st ->
            val rs = st.executeQuery("SELECT COUNT(*) FROM decisions")
            if (rs.next()) rs.getInt(1) else 0
        }
    }

    private fun queryOne(sql: String, param: String): DecisionResponse? {
        db.connection.prepareStatement(sql).use { ps ->
            ps.setString(1, param)
            val rs = ps.executeQuery()
            if (!rs.next()) return null
            return AppJson.instance.decodeFromString(DecisionResponse.serializer(), rs.getString(1))
        }
    }

    fun now(): String = Instant.now().toString()
}
