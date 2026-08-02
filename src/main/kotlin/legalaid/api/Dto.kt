package legalaid.api

import kotlinx.serialization.Serializable
import legalaid.model.ApplicantFacts
import legalaid.model.PackSelection
import legalaid.model.TraceStep

// ---------- Requests ----------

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
data class RuleImport(
    val ruleId: String,
    val ruleVersion: Int = 1,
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

// ---------- Responses ----------

@Serializable
data class DecisiveRule(val ruleId: String, val ruleVersion: Int, val packId: String)

@Serializable
data class PackRef(val packId: String, val contentHash: String)

/** The immutable decision snapshot: full facts, policy binding, result and trace. */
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

@Serializable
data class ImportResponse(
    val packId: String,
    val status: String,
    val contentHash: String,
)

@Serializable
data class FieldError(val field: String, val code: String, val message: String)

@Serializable
data class ErrorBody(val code: String, val message: String, val details: List<FieldError> = emptyList())

@Serializable
data class ErrorResponse(val error: ErrorBody)
