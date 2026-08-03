package org.legalaid.api

import kotlinx.serialization.Serializable
import org.legalaid.domain.*

@Serializable
data class DecisionRequest(
    val applicationId: String,
    val jurisdiction: String,
    val decisionDate: String,
    val disabilityKind: String? = null,
    val hasDisability: Boolean = false,
    val fixedIncome: Boolean? = null,
    val monthlyIncomeFen: Long? = null,
    val caseType: String,
    val lowIncomeCertificate: String? = null
) {
    fun toFacts(): ApplicantFacts = ApplicantFacts(
        applicationId = applicationId,
        jurisdiction = jurisdiction,
        disabilityKind = disabilityKind,
        hasDisability = hasDisability,
        fixedIncome = fixedIncome,
        monthlyIncomeFen = monthlyIncomeFen,
        caseType = caseType,
        lowIncomeCertificate = lowIncomeCertificate
    )
}

@Serializable
data class ErrorResponse(val error: String, val details: List<String> = emptyList())

@Serializable
data class HealthResponse(val status: String, val database: String, val seeded: Boolean)

@Serializable
data class PolicyPackDto(
    val id: String,
    val version: Int,
    val scope: String,
    val jurisdiction: String? = null,
    val precedence: Int,
    val effectiveFrom: String,
    val effectiveTo: String? = null,
    val succeeds: String? = null,
    val rules: List<RuleDefDto>,
    val importedAt: String,
    val contentHash: String
)

@Serializable
data class RuleDefDto(
    val id: String,
    val ruleType: String,
    val parameters: Map<String, String> = emptyMap()
)

@Serializable
data class ImportPolicyResponse(
    val id: String,
    val version: Int,
    val contentHash: String,
    val importedAt: String,
    val rules: List<RuleDefDto>
)

@Serializable
data class ImportRuleRequest(
    val id: String,
    val ruleType: String,
    val thresholdFen: Long? = null,
    val coveredDisabilityKinds: List<String>? = null,
    val coveredCaseTypes: List<String>? = null,
    val certificateType: String? = null
)

@Serializable
data class ImportPolicyRequest(
    val id: String,
    val scope: String,
    val jurisdiction: String? = null,
    val precedence: Int,
    val effectiveFrom: String,
    val effectiveTo: String? = null,
    val succeeds: String? = null,
    val version: Int = 0,
    val rules: List<ImportRuleRequest> = emptyList()
)
