package legalaid.engine

import legalaid.api.DecisionRequest
import legalaid.api.DecisionRequestValidator
import legalaid.api.DecisionResponse
import legalaid.api.DecisiveRule
import legalaid.api.ApiException
import legalaid.api.PackRef
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.model.ApplicantFacts
import legalaid.model.PolicyPack
import legalaid.support.AppJson
import legalaid.support.Hashing
import kotlinx.serialization.encodeToString
import java.time.LocalDate
import java.util.UUID

/** Stable hash of a fact set, independent of persistence metadata. */
internal fun factsHashOf(facts: ApplicantFacts): String =
    Hashing.sha256(AppJson.instance.encodeToString(facts))

/**
 * Stable hash of the policy set used for a decision: the sorted (packId, contentHash) pairs of
 * every pack active and in scope on the decision date. Importing a pack that is active on that
 * date changes this hash (=> a new snapshot); a pack that is not active on that date leaves it
 * unchanged (=> historical replay is idempotent).
 */
internal fun policySetHashOf(packs: List<PackRef>): String =
    Hashing.sha256(packs.sortedBy { it.packId }.joinToString("|") { "${it.packId}:${it.contentHash}" })

class DecisionService(
    private val policies: PolicyRepository,
    private val decisions: DecisionRepository,
    private val engine: DecisionEngine,
) {
    fun decide(req: DecisionRequest): DecisionResponse {
        val (facts, date) = DecisionRequestValidator.validate(req)
        val allPacks: List<PolicyPack> = policies.list().map { it.pack }

        val outcome = try {
            engine.decide(facts, date, allPacks)
        } catch (e: NoActiveNationalPolicyException) {
            throw ApiException(422, "NO_ACTIVE_NATIONAL_POLICY", "no active national policy on ${e.date}")
        }

        val packRefs = outcome.packSelection.map { PackRef(it.packId, it.contentHash) }
        val fHash = factsHashOf(facts)
        val pHash = policySetHashOf(packRefs)

        val response = DecisionResponse(
            decisionId = UUID.randomUUID().toString(),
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
            factsHash = fHash,
            policyPacks = packRefs,
            policySetHash = pHash,
            explanation = outcome.explanation,
            trace = outcome.trace,
            packSelection = outcome.packSelection,
            createdAt = decisions.now(),
        )
        return decisions.insertOrGetExisting(response)
    }
}
