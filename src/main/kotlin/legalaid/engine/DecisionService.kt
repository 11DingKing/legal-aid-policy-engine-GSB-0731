package legalaid.engine

import legalaid.api.DecisionRequest
import legalaid.api.DecisionRequestValidator
import legalaid.api.DecisionResponse
import legalaid.api.DecisiveRule
import legalaid.api.PackRef
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.model.PolicyPack
import legalaid.support.AppJson
import legalaid.support.Hashing
import java.time.Instant
import java.util.UUID

/**
 * Orchestrates one eligibility decision: validate -> load active packs -> run engine ->
 * persist an immutable snapshot bound to the exact policy set used.
 */
class DecisionService(
    private val policies: PolicyRepository,
    private val decisions: DecisionRepository,
    private val engine: DecisionEngine,
) {
    fun decide(request: DecisionRequest): DecisionResponse {
        val (facts, date) = DecisionRequestValidator.validate(request)
        val packs = policies.list().map { it.pack }
        val outcome = try {
            engine.decide(facts, date, packs)
        } catch (e: NoActiveNationalPolicyException) {
            throw legalaid.api.ApiException(
                422, "NO_ACTIVE_NATIONAL_POLICY",
                "No national policy pack is active on $date; cannot decide for that date.",
            )
        }

        val selected = outcome.packSelection.filter { it.selected }
        val policySetHash = Hashing.sha256(
            selected.sortedBy { it.packId }.joinToString("|") { "${it.packId}:${it.contentHash}" }
        )
        val factsHash = Hashing.sha256(
            AppJson.instance.encodeToString(legalaid.model.ApplicantFacts.serializer(), facts)
        )

        val snapshot = DecisionResponse(
            decisionId = "DEC-" + UUID.randomUUID(),
            applicantId = facts.applicantId,
            decisionDate = date.toString(),
            eligible = outcome.eligible,
            reasonCode = outcome.reasonCode,
            decisiveRule = DecisiveRule(
                ruleId = outcome.decisiveRuleId,
                ruleVersion = outcome.decisiveRuleVersion,
                packId = outcome.decisivePackId,
            ),
            appliedThresholdFen = outcome.appliedThresholdFen,
            facts = facts,
            factsHash = factsHash,
            policyPacks = selected.sortedBy { it.packId }.map { PackRef(it.packId, it.contentHash) },
            policySetHash = policySetHash,
            explanation = outcome.explanation,
            trace = outcome.trace,
            packSelection = outcome.packSelection,
            createdAt = Instant.now().toString(),
        )
        // Idempotent: identical facts + date + policy set returns the stored snapshot.
        return decisions.insertOrGetExisting(snapshot)
    }
}
