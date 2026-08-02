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
import legalaid.api.parseDate
import legalaid.api.parseEnum
import legalaid.api.validationError
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.support.AppJson
import legalaid.support.Hashing
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

enum class PolicyMode { PINNED, CURRENT }

/**
 * Reviews a stored decision without rewriting it.
 *
 *  - Fact correction: [ReviewRequest.factsOverride] is merged over the ORIGINAL facts,
 *    producing a new fact version with a field-level diff.
 *  - Policy backfill: `policyMode=CURRENT` re-decides against the packs imported now;
 *    `PINNED` re-decides against the exact pack versions bound in the original snapshot
 *    (verified by content hash).
 * The two dimensions are independent by construction: a correction review never sees
 * backfilled packs unless CURRENT is requested, and a backfill review never sees corrected
 * facts unless an override is supplied.
 */
class ReviewService(
    private val policies: PolicyRepository,
    private val decisions: DecisionRepository,
    private val reviews: ReviewRepository,
    private val engine: DecisionEngine,
) {
    fun review(req: ReviewRequest): ReviewResponse {
        val original = decisions.findById(req.originalDecisionId)
            ?: throw ApiException(404, "DECISION_NOT_FOUND", "No decision with id '${req.originalDecisionId}'")

        val errors = mutableListOf<FieldError>()
        val mode = when (req.policyMode) {
            "PINNED" -> PolicyMode.PINNED
            "CURRENT" -> PolicyMode.CURRENT
            else -> {
                errors += FieldError("policyMode", "UNKNOWN_ENUM", "Unknown policyMode '${req.policyMode}'. Valid values: PINNED, CURRENT")
                null
            }
        }
        val date = req.decisionDate?.let { parseDate("decisionDate", it, errors) }
            ?: LocalDate.parse(original.decisionDate)
        val effectiveFacts = applyOverrides(original.facts, req.factsOverride, errors)
        if (errors.isNotEmpty()) validationError(errors)

        val packs = when (mode!!) {
            PolicyMode.PINNED -> original.policyPacks.map { ref ->
                val row = policies.find(ref.packId)
                    ?: throw ApiException(409, "REVIEW_POLICY_UNAVAILABLE",
                        "Pack '${ref.packId}' bound in the original snapshot is no longer available")
                val hash = policies.contentHash(row.first)
                if (hash != ref.contentHash) {
                    throw ApiException(409, "POLICY_HASH_MISMATCH",
                        "Pack '${ref.packId}' content hash differs from the original snapshot")
                }
                row.first
            }
            PolicyMode.CURRENT -> policies.list().map { it.pack }
        }

        val outcome = try {
            engine.decide(effectiveFacts, date, packs)
        } catch (e: NoActiveNationalPolicyException) {
            throw ApiException(422, "NO_ACTIVE_NATIONAL_POLICY",
                "No national policy pack is active on $date; cannot review for that date.")
        }

        val selected = outcome.packSelection.filter { it.selected }.sortedBy { it.packId }
        val policySetHash = Hashing.sha256(selected.joinToString("|") { "${it.packId}:${it.contentHash}" })
        val factsHash = Hashing.sha256(AppJson.instance.encodeToString(ApplicantFacts.serializer(), effectiveFacts))
        val diff = diffFacts(original.facts, effectiveFacts)

        val originalPackIds = original.policyPacks.map { it.packId }.toSet()
        val reviewPackIds = selected.map { it.packId }.toSet()

        val changed = original.reasonCode != outcome.reasonCode || original.eligible != outcome.eligible
        val transition = when {
            !original.eligible && outcome.eligible -> "GRANTED"
            original.eligible && !outcome.eligible -> "LOST"
            else -> "UNCHANGED"
        }

        val response = ReviewResponse(
            reviewId = "REV-" + UUID.randomUUID(),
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
            factVersion = FactsVersion(
                source = if (diff.isEmpty()) "ORIGINAL_SNAPSHOT" else "ORIGINAL_WITH_OVERRIDES",
                facts = effectiveFacts,
                factsHash = factsHash,
                diff = diff,
            ),
            policyVersion = PolicyVersion(
                mode = mode.name,
                packs = selected.map { PackRef(it.packId, it.contentHash) },
                policySetHash = policySetHash,
                addedVsOriginal = (reviewPackIds - originalPackIds).sorted(),
                removedVsOriginal = (originalPackIds - reviewPackIds).sorted(),
            ),
            eligible = outcome.eligible,
            reasonCode = outcome.reasonCode,
            decisiveRule = DecisiveRule(outcome.decisiveRuleId, outcome.decisiveRuleVersion, outcome.decisivePackId),
            appliedThresholdFen = outcome.appliedThresholdFen,
            explanation = outcome.explanation,
            trace = outcome.trace,
            packSelection = outcome.packSelection,
            reasonTransition = ReasonTransition(
                fromReasonCode = original.reasonCode,
                toReasonCode = outcome.reasonCode,
                eligibleBefore = original.eligible,
                eligibleAfter = outcome.eligible,
                transition = transition,
            ),
            invalidatedReasonCodes = if (changed) listOf(original.reasonCode) else emptyList(),
            hitReasonCodes = listOf(outcome.reasonCode),
            createdAt = Instant.now().toString(),
        )
        return reviews.insertOrGetExisting(response)
    }

    private fun applyOverrides(
        base: ApplicantFacts,
        o: FactsOverride?,
        errors: MutableList<FieldError>,
    ): ApplicantFacts {
        if (o == null) return base
        val caseType = o.caseType?.let { parseEnum<CaseType>("factsOverride.caseType", it, errors) }
        val disabilityKind = o.disabilityKind?.let { parseEnum<DisabilityKind>("factsOverride.disabilityKind", it, errors) }
        val certificates = o.certificates?.mapNotNull { parseEnum<CertType>("factsOverride.certificates", it, errors) }?.toSet()
        if (o.monthlyIncomeFen != null && o.monthlyIncomeFen < 0) {
            errors += FieldError("factsOverride.monthlyIncomeFen", "NEGATIVE_INCOME",
                "monthlyIncomeFen must be >= 0 (got ${o.monthlyIncomeFen})")
        }
        return base.copy(
            jurisdiction = o.jurisdiction ?: base.jurisdiction,
            caseType = caseType ?: base.caseType,
            disabilityKind = disabilityKind ?: base.disabilityKind,
            fixedIncome = o.fixedIncome ?: base.fixedIncome,
            monthlyIncomeFen = o.monthlyIncomeFen ?: base.monthlyIncomeFen,
            certificates = certificates ?: base.certificates,
        )
    }

    companion object {
        /** Field-level diff in a fixed, declared order (deterministic output). */
        fun diffFacts(a: ApplicantFacts, b: ApplicantFacts): List<FieldDiff> {
            val out = mutableListOf<FieldDiff>()
            if (a.jurisdiction != b.jurisdiction) out += FieldDiff("jurisdiction", a.jurisdiction, b.jurisdiction)
            if (a.caseType != b.caseType) out += FieldDiff("caseType", a.caseType.name, b.caseType.name)
            if (a.disabilityKind != b.disabilityKind) {
                out += FieldDiff("disabilityKind", a.disabilityKind?.name, b.disabilityKind?.name)
            }
            if (a.fixedIncome != b.fixedIncome) out += FieldDiff("fixedIncome", a.fixedIncome.toString(), b.fixedIncome.toString())
            if (a.monthlyIncomeFen != b.monthlyIncomeFen) {
                out += FieldDiff("monthlyIncomeFen", a.monthlyIncomeFen.toString(), b.monthlyIncomeFen.toString())
            }
            if (a.certificates != b.certificates) {
                out += FieldDiff("certificates",
                    a.certificates.map { it.name }.sorted().joinToString(","),
                    b.certificates.map { it.name }.sorted().joinToString(","))
            }
            return out
        }
    }
}
