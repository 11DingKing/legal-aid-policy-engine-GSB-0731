package org.legalaid.engine

import org.legalaid.domain.ApplicantFacts
import org.legalaid.domain.DecisionSnapshot
import org.legalaid.snapshot.SnapshotStore
import org.legalaid.validation.FactValidator

class DecisionService(
    private val engine: DecisionEngine,
    private val snapshots: SnapshotStore
) {
    fun decide(facts: ApplicantFacts, decisionDate: String): DecisionSnapshot {
        FactValidator.requireValid(facts, decisionDate)
        val existing = snapshots.findSnapshot(
            applicationId = facts.applicationId,
            decisionDate = decisionDate,
            facts = facts,
            policyVersions = engine.activePolicyVersions(decisionDate, facts.jurisdiction)
        )
        if (existing != null) return existing

        val outcome = engine.decide(facts, decisionDate)
        return snapshots.save(facts, decisionDate, outcome)
    }
}
