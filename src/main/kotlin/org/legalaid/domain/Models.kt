package org.legalaid.domain

import kotlinx.serialization.Serializable

@Serializable
data class ApplicantFacts(
    val applicationId: String,
    val jurisdiction: String,
    val disabilityKind: String? = null,
    val hasDisability: Boolean = false,
    val fixedIncome: Boolean? = null,
    val monthlyIncomeFen: Long? = null,
    val caseType: String,
    val lowIncomeCertificate: String? = null
)

@Serializable
data class RuleParameters(
    val thresholdFen: Long? = null,
    val coveredDisabilityKinds: List<DisabilityKind>? = null,
    val coveredCaseTypes: List<CaseType>? = null,
    val certificateType: String? = null
)

@Serializable
data class RuleDef(
    val id: String,
    val ruleType: RuleType,
    val parameters: RuleParameters = RuleParameters()
)

@Serializable
data class PolicyPack(
    val id: String,
    val version: Int,
    val scope: PolicyScope,
    val jurisdiction: String?,
    val precedence: Int,
    val effectiveFrom: String,
    val effectiveTo: String? = null,
    val succeeds: String? = null,
    val rules: List<RuleDef>,
    val importedAt: String,
    val contentHash: String
)

@Serializable
data class TraceEntry(
    val step: Int,
    val ruleId: String,
    val ruleType: RuleType,
    val policyPackId: String,
    val policyPackVersion: Int,
    val precedence: Int,
    val scope: PolicyScope,
    val matched: Boolean,
    val conclusion: String,
    val reasonCode: ReasonCode? = null,
    val factFields: List<String>,
    val parameterValues: Map<String, String>,
    val explanation: String
)

@Serializable
data class PolicyVersionRef(
    val policyPackId: String,
    val version: Int,
    val precedence: Int,
    val scope: PolicyScope,
    val contentHash: String
)

@Serializable
data class DecisionSnapshot(
    val snapshotId: String,
    val applicationId: String,
    val decisionDate: String,
    val facts: ApplicantFacts,
    val result: DecisionResult,
    val reasonCode: ReasonCode,
    val policyVersions: List<PolicyVersionRef>,
    val trace: List<TraceEntry>,
    val createdAt: String
)
