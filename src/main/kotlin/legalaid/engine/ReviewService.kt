package legalaid.engine

import legalaid.api.ApiException
import legalaid.api.DecisiveRule
import legalaid.api.FactsOverride
import legalaid.api.FactsVersion
import legalaid.api.FieldDiff
import legalaid.api.FieldError
import legalaid.api.OriginalDecisionRef
import legalaid.api.PackRef
import legalaid.api.PolicyVersion
import legalaid.api.ReasonTransition
import legalaid.api.ReviewRequest
import legalaid.api.ReviewResponse
import legalaid.api.parseEnum
import legalaid.api.validationError
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.PolicyPack
import java.time.LocalDate
import java.util.UUID

/** Which policy set a review evaluates against. */
enum class PolicyMode {
    /** Use the exact policy set the original decision was made under, even after later imports. */
    PINNED,

    /** Use the packs currently loaded (a backfill), keeping the original facts unless overridden. */
    CURRENT,
}

/**
 * Re-examines a prior decision under a corrected fact version and/or a different policy set.
 * Reviews never rewrite the original snapshot; they produce their own immutable, idempotent row
 * and explain exactly what changed (facts diff, policy diff, reason transition).
 */
class ReviewService(
    private val policies: PolicyRepository,
    private val decisions: DecisionRepository,
    private val reviews: ReviewRepository,
    private val engine: DecisionEngine,
) {
    fun review(req: ReviewRequest): ReviewResponse {
        val original = decisions.findById(req.originalDecisionId)
            ?: throw ApiException(404, "DECISION_NOT_FOUND", "decision ${req.originalDecisionId} not found")

        val errors = mutableListOf<FieldError>()
        val mode = if (req.policyMode == null) PolicyMode.PINNED
        else parseEnum<PolicyMode>(req.policyMode, "policyMode", errors) ?: PolicyMode.PINNED
        val date = if (req.decisionDate == null) LocalDate.parse(original.decisionDate)
        else runCatching { LocalDate.parse(req.decisionDate) }.getOrElse {
            errors += FieldError("decisionDate", "MALFORMED_DATE", "decisionDate must be an ISO date (yyyy-MM-dd)")
            LocalDate.parse(original.decisionDate)
        }

        val originalFacts = original.facts
        val newFacts = applyOverrides(originalFacts, req.factsOverride, errors)
        if (errors.isNotEmpty()) validationError(errors)

        // ---- Resolve the candidate policy packs for the requested mode. ----
        val candidates: List<PolicyPack> = when (mode) {
            PolicyMode.CURRENT -> policies.list().map { it.pack }
            PolicyMode.PINNED -> original.policyPacks.map { ref ->
                val found = policies.find(ref.packId)
                    ?: throw ApiException(422, "REVIEW_POLICY_UNAVAILABLE",
                        "pinned pack ${ref.packId} is no longer available")
                if (found.second != ref.contentHash) {
                    throw ApiException(409, "POLICY_HASH_MISMATCH",
                        "pinned pack ${ref.packId} content changed since the original decision")
                }
                found.first
            }
        }

        val outcome = try {
            engine.decide(newFacts, date, candidates)
        } catch (e: NoActiveNationalPolicyException) {
            throw ApiException(422, "NO_ACTIVE_NATIONAL_POLICY", "no active national policy on ${e.date}")
        }

        val newPackRefs = outcome.packSelection.map { PackRef(it.packId, it.contentHash) }
        val originalPackIds = original.policyPacks.map { it.packId }.toSet()
        val newPackIds = newPackRefs.map { it.packId }.toSet()

        val factsSource = if (req.factsOverride == null) "ORIGINAL_SNAPSHOT" else "ORIGINAL_WITH_OVERRIDES"
        val factVersion = FactsVersion(
            source = factsSource,
            facts = newFacts,
            factsHash = factsHashOf(newFacts),
            diff = factsDiff(originalFacts, newFacts),
        )
        val policyVersion = PolicyVersion(
            mode = mode.name,
            packs = newPackRefs,
            policySetHash = policySetHashOf(newPackRefs),
            addedVsOriginal = (newPackIds - originalPackIds).sorted(),
            removedVsOriginal = (originalPackIds - newPackIds).sorted(),
        )
        val transition = ReasonTransition(
            fromReasonCode = original.reasonCode,
            toReasonCode = outcome.reasonCode,
            eligibleBefore = original.eligible,
            eligibleAfter = outcome.eligible,
            transition = when {
                !original.eligible && outcome.eligible -> "GRANTED"
                original.eligible && !outcome.eligible -> "LOST"
                else -> "UNCHANGED"
            },
        )

        val response = ReviewResponse(
            reviewId = UUID.randomUUID().toString(),
            original = OriginalDecisionRef(
                decisionId = original.decisionId,
                decisionDate = original.decisionDate,
                eligible = original.eligible,
                reasonCode = original.reasonCode,
                decisiveRule = original.decisiveRule,
                factsHash = original.factsHash,
                policySetHash = original.policySetHash,
                policyPacks = original.policyPacks,
            ),
            decisionDate = date.toString(),
            factVersion = factVersion,
            policyVersion = policyVersion,
            eligible = outcome.eligible,
            reasonCode = outcome.reasonCode,
            decisiveRule = DecisiveRule(
                ruleId = outcome.decisiveRuleId,
                ruleVersion = outcome.decisiveRuleVersion,
                packId = outcome.decisivePackId,
            ),
            appliedThresholdFen = outcome.appliedThresholdFen,
            explanation = outcome.explanation,
            trace = outcome.trace,
            packSelection = outcome.packSelection,
            reasonTransition = transition,
            invalidatedReasonCodes = if (original.reasonCode != outcome.reasonCode) listOf(original.reasonCode) else emptyList(),
            hitReasonCodes = listOf(outcome.reasonCode),
            createdAt = decisions.now(),
        )
        return reviews.insertOrGetExisting(response)
    }

    private fun applyOverrides(
        base: ApplicantFacts,
        override: FactsOverride?,
        errors: MutableList<FieldError>,
    ): ApplicantFacts {
        if (override == null) return base
        val caseType = override.caseType?.let { parseEnum<CaseType>(it, "factsOverride.caseType", errors) } ?: base.caseType
        val disabilityKind = if (override.disabilityKind != null) {
            parseEnum<DisabilityKind>(override.disabilityKind, "factsOverride.disabilityKind", errors)
        } else base.disabilityKind
        val certificates = if (override.certificates != null) {
            override.certificates.mapNotNull { parseEnum<CertType>(it, "factsOverride.certificates", errors) }.toSet()
        } else base.certificates
        val income = override.monthlyIncomeFen ?: base.monthlyIncomeFen
        if (income < 0) {
            errors += FieldError("factsOverride.monthlyIncomeFen", "NEGATIVE_INCOME", "monthlyIncomeFen must be >= 0")
        }
        return base.copy(
            jurisdiction = override.jurisdiction ?: base.jurisdiction,
            caseType = caseType,
            disabilityKind = disabilityKind,
            fixedIncome = override.fixedIncome ?: base.fixedIncome,
            monthlyIncomeFen = income,
            certificates = certificates,
        )
    }

    private fun factsDiff(before: ApplicantFacts, after: ApplicantFacts): List<FieldDiff> {
        val diffs = mutableListOf<FieldDiff>()
        fun cmp(field: String, a: Any?, b: Any?) {
            if (a != b) diffs += FieldDiff(field, a.toString(), b.toString())
        }
        cmp("jurisdiction", before.jurisdiction, after.jurisdiction)
        cmp("caseType", before.caseType, after.caseType)
        cmp("disabilityKind", before.disabilityKind, after.disabilityKind)
        cmp("fixedIncome", before.fixedIncome, after.fixedIncome)
        cmp("monthlyIncomeFen", before.monthlyIncomeFen, after.monthlyIncomeFen)
        cmp("certificates", before.certificates.map { it.name }.sorted(), after.certificates.map { it.name }.sorted())
        return diffs.sortedBy { it.field }
    }

    companion object
}
