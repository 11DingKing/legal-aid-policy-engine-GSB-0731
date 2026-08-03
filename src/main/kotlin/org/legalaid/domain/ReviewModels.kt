package org.legalaid.domain

import kotlinx.serialization.Serializable

@Serializable
data class FieldDiff(
    val field: String,
    val before: String? = null,
    val after: String? = null,
    val changed: Boolean
)

@Serializable
enum class ChangeType { HIT, FAILED, UNCHANGED_GRANTED, UNCHANGED_DENIED, NEWLY_GRANTED, NEWLY_DENIED }

@Serializable
data class ReasonCodeChange(
    val reasonCode: ReasonCode,
    val inOriginal: Boolean,
    val inReview: Boolean,
    val change: ChangeType,
    val explanation: String
)

@Serializable
data class ReviewResult(
    val reviewId: String,
    val originalSnapshotId: String,
    val applicationId: String,
    val reviewDate: String,
    val originalDecisionDate: String,
    val factCorrected: Boolean,
    val policyBackfilled: Boolean,
    val factVersionHash: String,
    val policyVersionHash: String,
    val originalResult: DecisionResult,
    val originalReasonCode: ReasonCode,
    val reviewResult: DecisionResult,
    val reviewReasonCode: ReasonCode,
    val fieldDiffs: List<FieldDiff>,
    val reasonCodeChanges: List<ReasonCodeChange>,
    val reviewTrace: List<TraceEntry>,
    val reviewPolicyVersions: List<PolicyVersionRef>,
    val replayChain: List<ReplayStep>,
    val createdAt: String
)

@Serializable
data class ReplayStep(
    val step: Int,
    val ruleId: String,
    val policyPackId: String,
    val policyPackVersion: Int,
    val scope: PolicyScope,
    val precedence: Int,
    val conclusion: String,
    val reasonCode: ReasonCode?,
    val factFields: List<String>,
    val explanation: String
)

@Serializable
data class PolicyVersionPin(
    val policyPackId: String,
    val version: Int
)

@Serializable
data class ReviewRequest(
    val originalSnapshotId: String,
    val reviewDate: String,
    val correctedFacts: ApplicantFacts? = null,
    val pinnedPolicyVersions: List<PolicyVersionPin>? = null
)
