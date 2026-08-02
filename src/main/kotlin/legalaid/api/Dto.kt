package legalaid.api

import kotlinx.serialization.Serializable
import legalaid.model.ApplicantFacts
import legalaid.model.PackSelection
import legalaid.model.TraceStep

/** Inbound request to import/replace-by-content one policy pack. */
@Serializable
data class RuleImport(
    val ruleId: String,
    val ruleVersion: Int,
    val kind: String,
    val disabilityKinds: List<String> = emptyList(),
    val thresholdFen: Long? = null,
    val certificates: List<String> = emptyList(),
    val reasonEligible: String,
    val reasonIneligible: String? = null,
)

@Serializable
data class PolicyPackImport(
    val packId: String,
    val level: String,
    val jurisdiction: String? = null,
    val effectiveFrom: String,
    val effectiveTo: String? = null,
    val precedence: Int,
    val supersedes: String? = null,
    val rules: List<RuleImport>,
)

@Serializable
data class ImportResponse(
    val packId: String,
    val status: String,
    val contentHash: String,
)

@Serializable
data class PolicyPackResponse(
    val packId: String,
    val level: String,
    val jurisdiction: String? = null,
    val effectiveFrom: String,
    val effectiveTo: String? = null,
    val precedence: Int,
    val supersedes: String? = null,
    val rules: List<RuleImport>,
    val contentHash: String,
    val importedAt: String,
)

/** Inbound decision request in wire form (strings for enums/dates so we can validate them). */
@Serializable
data class DecisionRequest(
    val applicantId: String,
    val jurisdiction: String,
    val caseType: String,
    val disabilityKind: String? = null,
    val fixedIncome: Boolean,
    val monthlyIncomeFen: Long,
    val certificates: List<String> = emptyList(),
    val decisionDate: String,
)

@Serializable
data class DecisiveRule(
    val ruleId: String,
    val ruleVersion: Int,
    val packId: String,
)

@Serializable
data class PackRef(
    val packId: String,
    val contentHash: String,
)

/** Immutable decision snapshot returned by the API and persisted verbatim. */
@Serializable
data class DecisionResponse(
    val decisionId: String,
    val applicantId: String,
    val decisionDate: String,
    val eligible: Boolean,
    val reasonCode: String,
    val decisiveRule: DecisiveRule,
    val appliedThresholdFen: Long? = null,
    val facts: ApplicantFacts,
    val factsHash: String,
    val policyPacks: List<PackRef>,
    val policySetHash: String,
    val explanation: String,
    val trace: List<TraceStep>,
    val packSelection: List<PackSelection>,
    val createdAt: String,
)

/** Optional field-level corrections applied to the original facts during a review. */
@Serializable
data class FactsOverride(
    val jurisdiction: String? = null,
    val caseType: String? = null,
    val disabilityKind: String? = null,
    val fixedIncome: Boolean? = null,
    val monthlyIncomeFen: Long? = null,
    val certificates: List<String>? = null,
)

@Serializable
data class ReviewRequest(
    val originalDecisionId: String,
    val decisionDate: String? = null,
    val policyMode: String? = null,
    val factsOverride: FactsOverride? = null,
)

@Serializable
data class FieldDiff(
    val field: String,
    val before: String,
    val after: String,
)

@Serializable
data class FactsVersion(
    val source: String,
    val facts: ApplicantFacts,
    val factsHash: String,
    val diff: List<FieldDiff>,
)

@Serializable
data class PolicyVersion(
    val mode: String,
    val packs: List<PackRef>,
    val policySetHash: String,
    val addedVsOriginal: List<String>,
    val removedVsOriginal: List<String>,
)

@Serializable
data class OriginalDecisionRef(
    val decisionId: String,
    val decisionDate: String,
    val eligible: Boolean,
    val reasonCode: String,
    val decisiveRule: DecisiveRule,
    val factsHash: String,
    val policySetHash: String,
    val policyPacks: List<PackRef>,
)

@Serializable
data class ReasonTransition(
    val fromReasonCode: String,
    val toReasonCode: String,
    val eligibleBefore: Boolean,
    val eligibleAfter: Boolean,
    val transition: String,
)

/** Immutable review snapshot: what changed vs the original and the recomputed outcome. */
@Serializable
data class ReviewResponse(
    val reviewId: String,
    val original: OriginalDecisionRef,
    val decisionDate: String,
    val factVersion: FactsVersion,
    val policyVersion: PolicyVersion,
    val eligible: Boolean,
    val reasonCode: String,
    val decisiveRule: DecisiveRule,
    val appliedThresholdFen: Long? = null,
    val explanation: String,
    val trace: List<TraceStep>,
    val packSelection: List<PackSelection>,
    val reasonTransition: ReasonTransition,
    val invalidatedReasonCodes: List<String>,
    val hitReasonCodes: List<String>,
    val createdAt: String,
)

@Serializable
data class FieldError(
    val field: String,
    val code: String,
    val message: String,
)

@Serializable
data class ErrorBody(
    val code: String,
    val message: String,
    val details: List<FieldError> = emptyList(),
)

@Serializable
data class ErrorResponse(
    val error: ErrorBody,
)
