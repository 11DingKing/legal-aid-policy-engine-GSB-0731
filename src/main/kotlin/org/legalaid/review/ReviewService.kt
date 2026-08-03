package org.legalaid.review

import org.legalaid.domain.*
import org.legalaid.engine.DecisionEngine
import org.legalaid.policy.PolicyRepository
import org.legalaid.snapshot.SnapshotStore
import org.legalaid.validation.FactValidator

class OriginalSnapshotNotFoundException(id: String) :
    RuntimeException("Original decision snapshot not found: $id")

class ReviewService(
    private val engine: DecisionEngine,
    private val snapshots: SnapshotStore,
    private val reviews: ReviewStore,
    private val policyRepo: PolicyRepository
) {
    fun review(request: ReviewRequest): ReviewResult {
        val original = snapshots.getById(request.originalSnapshotId)
            ?: throw OriginalSnapshotNotFoundException(request.originalSnapshotId)

        FactValidator.requireValid(original.facts, request.reviewDate)
        if (request.correctedFacts != null) {
            FactValidator.requireValid(request.correctedFacts, request.reviewDate)
        }

        val reviewFacts = request.correctedFacts ?: original.facts
        val factCorrected = request.correctedFacts != null

        val activePacks = if (request.pinnedPolicyVersions != null) {
            policyRepo.loadPackVersions(request.pinnedPolicyVersions)
        } else {
            policyRepo.activePacksAt(request.reviewDate, reviewFacts.jurisdiction)
        }

        val originalPolicyIds = original.policyVersions.map { it.policyPackId }.toSet()
        val reviewPolicyIds = activePacks.map { it.id }.toSet()
        val policyBackfilled = reviewPolicyIds != originalPolicyIds ||
            activePacks.map { it.id to it.version }.toSet() !=
            original.policyVersions.map { it.policyPackId to it.version }.toSet()

        val outcome = engine.decideWithPacks(reviewFacts, request.reviewDate, activePacks)

        val factVersionHash = ReviewStore.factHash(reviewFacts, request.reviewDate)
        val policyVersionHash = ReviewStore.policyHash(outcome.policyVersions)
        val reviewId = ReviewStore.generateReviewId(
            original.snapshotId, request.reviewDate, factVersionHash, policyVersionHash
        )

        val existing = reviews.findReview(
            original.snapshotId, request.reviewDate, factVersionHash, policyVersionHash
        )
        if (existing != null) return existing

        val fieldDiffs = computeFieldDiffs(original.facts, reviewFacts)
        val reasonCodeChanges = computeReasonCodeChanges(
            original.reasonCode, outcome.reasonCode,
            original.policyVersions, outcome.policyVersions
        )
        val replayChain = outcome.trace.map {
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

        val review = ReviewResult(
            reviewId = reviewId,
            originalSnapshotId = original.snapshotId,
            applicationId = original.applicationId,
            reviewDate = request.reviewDate,
            originalDecisionDate = original.decisionDate,
            factCorrected = factCorrected,
            policyBackfilled = policyBackfilled,
            factVersionHash = factVersionHash,
            policyVersionHash = policyVersionHash,
            originalResult = original.result,
            originalReasonCode = original.reasonCode,
            reviewResult = outcome.result,
            reviewReasonCode = outcome.reasonCode,
            fieldDiffs = fieldDiffs,
            reasonCodeChanges = reasonCodeChanges,
            reviewTrace = outcome.trace,
            reviewPolicyVersions = outcome.policyVersions,
            replayChain = replayChain,
            createdAt = ReviewStore.nowIso()
        )

        return reviews.save(review)
    }

    private fun computeFieldDiffs(
        original: ApplicantFacts,
        corrected: ApplicantFacts
    ): List<FieldDiff> {
        val fields = listOf(
            "applicationId" to (original.applicationId to corrected.applicationId),
            "jurisdiction" to (original.jurisdiction to corrected.jurisdiction),
            "disabilityKind" to (original.disabilityKind to corrected.disabilityKind),
            "hasDisability" to (original.hasDisability.toString() to corrected.hasDisability.toString()),
            "fixedIncome" to (original.fixedIncome?.toString() to corrected.fixedIncome?.toString()),
            "monthlyIncomeFen" to (original.monthlyIncomeFen?.toString() to corrected.monthlyIncomeFen?.toString()),
            "caseType" to (original.caseType to corrected.caseType),
            "lowIncomeCertificate" to (original.lowIncomeCertificate to corrected.lowIncomeCertificate)
        )
        return fields.map { (name, values) ->
            val (before, after) = values
            FieldDiff(
                field = name,
                before = before,
                after = after,
                changed = before != after
            )
        }
    }

    private fun computeReasonCodeChanges(
        originalReason: ReasonCode,
        reviewReason: ReasonCode,
        originalPolicies: List<PolicyVersionRef>,
        reviewPolicies: List<PolicyVersionRef>
    ): List<ReasonCodeChange> {
        val allReasons = (ReasonCode.entries).filter {
            it != ReasonCode.NO_ELIGIBILITY_RULE_MATCHED
        }

        val originalGranted = isGranting(originalReason)
        val reviewGranted = isGranting(reviewReason)

        return allReasons.mapNotNull { reason ->
            val inOrig = reason == originalReason
            val inRev = reason == reviewReason

            if (!inOrig && !inRev) return@mapNotNull null

            val change = when {
                inOrig && inRev && originalGranted && reviewGranted -> ChangeType.UNCHANGED_GRANTED
                inOrig && inRev && !originalGranted && !reviewGranted -> ChangeType.UNCHANGED_DENIED
                inOrig && !inRev && originalGranted -> ChangeType.FAILED
                !inOrig && inRev && reviewGranted -> ChangeType.NEWLY_GRANTED
                inOrig && !inRev && !originalGranted -> ChangeType.FAILED
                !inOrig && inRev && !reviewGranted -> ChangeType.NEWLY_DENIED
                else -> ChangeType.HIT
            }

            val explanation = buildReasonExplanation(
                reason, inOrig, inRev, change, originalPolicies, reviewPolicies
            )

            ReasonCodeChange(
                reasonCode = reason,
                inOriginal = inOrig,
                inReview = inRev,
                change = change,
                explanation = explanation
            )
        }
    }

    private fun buildReasonExplanation(
        reason: ReasonCode,
        inOrig: Boolean,
        inRev: Boolean,
        change: ChangeType,
        originalPolicies: List<PolicyVersionRef>,
        reviewPolicies: List<PolicyVersionRef>
    ): String {
        val origIds = originalPolicies.joinToString(", ") { "${it.policyPackId}:${it.version}" }
        val revIds = reviewPolicies.joinToString(", ") { "${it.policyPackId}:${it.version}" }
        val presence = "inOriginal=$inOrig, inReview=$inRev"
        return when (change) {
            ChangeType.UNCHANGED_GRANTED -> "$reason remains a granting reason in both decisions ($presence)."
            ChangeType.UNCHANGED_DENIED -> "$reason remains a denying reason in both decisions ($presence)."
            ChangeType.HIT -> "$reason is present in both decisions ($presence)."
            ChangeType.FAILED -> "$reason was active in the original ($origIds) but is no longer the deciding reason in the review ($revIds) ($presence)."
            ChangeType.NEWLY_GRANTED -> "$reason newly grants eligibility in the review (policies: $revIds) that did not decide the original ($origIds) ($presence)."
            ChangeType.NEWLY_DENIED -> "$reason newly denies eligibility in the review (policies: $revIds) that did not decide the original ($origIds) ($presence)."
        }
    }

    private fun isGranting(reason: ReasonCode): Boolean = reason in setOf(
        ReasonCode.ECON_CHECK_WAIVED_NO_FIXED_INCOME,
        ReasonCode.CRIMINAL_NOTICE_COVERED,
        ReasonCode.INCOME_WITHIN_THRESHOLD,
        ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE
    )
}
