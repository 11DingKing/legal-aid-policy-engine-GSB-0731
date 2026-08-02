package org.legalaid.engine

import org.legalaid.domain.*

sealed class RuleConclusion {
    abstract val matched: Boolean
    abstract val reasonCode: ReasonCode?
    abstract val factFields: List<String>
    abstract val parameterValues: Map<String, String>
    abstract val explanation: String

    data class Eligible(
        override val reasonCode: ReasonCode,
        override val factFields: List<String>,
        override val parameterValues: Map<String, String>,
        override val explanation: String
    ) : RuleConclusion() {
        override val matched = true
    }

    data class Ineligible(
        override val reasonCode: ReasonCode,
        override val factFields: List<String>,
        override val parameterValues: Map<String, String>,
        override val explanation: String
    ) : RuleConclusion() {
        override val matched = true
    }

    data class NotMatched(
        override val factFields: List<String>,
        override val parameterValues: Map<String, String>,
        override val explanation: String
    ) : RuleConclusion() {
        override val matched = false
        override val reasonCode: ReasonCode? = null
    }

    data class Skipped(
        override val explanation: String
    ) : RuleConclusion() {
        override val matched = false
        override val reasonCode: ReasonCode? = null
        override val factFields: List<String> = emptyList()
        override val parameterValues: Map<String, String> = emptyMap()
    }
}

object RuleEvaluator {

    fun evaluate(rule: RuleDef, facts: ApplicantFacts, waiverActive: Boolean): RuleConclusion {
        return when (rule.ruleType) {
            RuleType.NO_FIXED_INCOME_WAIVER -> evalNoFixedIncome(rule, facts)
            RuleType.CRIMINAL_NOTICE -> evalCriminalNotice(rule, facts)
            RuleType.INCOME_THRESHOLD -> {
                if (waiverActive) {
                    RuleConclusion.Skipped("Income verification waived because fixedIncome=false (no-fixed-income rule matched).")
                } else {
                    evalIncomeThreshold(rule, facts)
                }
            }
            RuleType.LOW_INCOME_CERTIFICATE -> evalLowIncomeCertificate(rule, facts)
        }
    }

    private fun evalNoFixedIncome(rule: RuleDef, facts: ApplicantFacts): RuleConclusion {
        val fields = listOf("hasDisability", "fixedIncome")
        val hasDisability = facts.hasDisability || !facts.disabilityKind.isNullOrBlank()
        val fixedIncome = facts.fixedIncome
        val params = mapOf("ruleId" to rule.id, "ruleType" to "NO_FIXED_INCOME_WAIVER")
        return if (hasDisability && fixedIncome == false) {
            RuleConclusion.Eligible(
                reasonCode = ReasonCode.ECON_CHECK_WAIVED_NO_FIXED_INCOME,
                factFields = fields,
                parameterValues = params,
                explanation = "Applicant has a disability and no fixed income; economic-status verification is waived."
            )
        } else {
            RuleConclusion.NotMatched(
                factFields = fields,
                parameterValues = params,
                explanation = "Waiver requires hasDisability=true and fixedIncome=false (hasDisability=$hasDisability, fixedIncome=$fixedIncome)."
            )
        }
    }

    private fun evalCriminalNotice(rule: RuleDef, facts: ApplicantFacts): RuleConclusion {
        val fields = listOf("disabilityKind", "caseType")
        val coveredKinds = rule.parameters.coveredDisabilityKinds.orEmpty()
        val coveredCases = rule.parameters.coveredCaseTypes.orEmpty()
        val params = buildMap {
            put("coveredDisabilityKinds", coveredKinds.joinToString(",") { it.name })
            put("coveredCaseTypes", coveredCases.joinToString(",") { it.name })
        }
        val kind = facts.disabilityKind?.let { DisabilityKind.fromString(it) }
        val caseType = CaseType.fromString(facts.caseType)
        val kindCovered = kind != null && kind in coveredKinds
        val caseCovered = caseType != null && caseType in coveredCases
        return if (kindCovered && caseCovered) {
            RuleConclusion.Eligible(
                reasonCode = ReasonCode.CRIMINAL_NOTICE_COVERED,
                factFields = fields,
                parameterValues = params,
                explanation = "Disability kind $kind with case type ${caseType!!.name} is covered for notified criminal defense."
            )
        } else {
            RuleConclusion.NotMatched(
                factFields = fields,
                parameterValues = params,
                explanation = "Criminal-notice coverage requires a covered disability kind and CRIMINAL_NOTICE case (kindCovered=$kindCovered, caseCovered=$caseCovered)."
            )
        }
    }

    private fun evalIncomeThreshold(rule: RuleDef, facts: ApplicantFacts): RuleConclusion {
        val fields = listOf("monthlyIncomeFen")
        val threshold = rule.parameters.thresholdFen
        val params = buildMap {
            put("thresholdFen", threshold?.toString() ?: "unset")
        }
        val income = facts.monthlyIncomeFen
        if (threshold == null) {
            return RuleConclusion.NotMatched(
                factFields = fields,
                parameterValues = params,
                explanation = "No income threshold defined by this pack; cannot evaluate income test."
            )
        }
        if (income == null) {
            return RuleConclusion.NotMatched(
                factFields = fields,
                parameterValues = params,
                explanation = "Applicant monthlyIncomeFen not provided; income test not applied."
            )
        }
        return if (income <= threshold) {
            RuleConclusion.Eligible(
                reasonCode = ReasonCode.INCOME_WITHIN_THRESHOLD,
                factFields = fields,
                parameterValues = params + ("comparison" to "$income <= $threshold"),
                explanation = "Monthly income $income fen is within threshold $threshold fen."
            )
        } else {
            RuleConclusion.Ineligible(
                reasonCode = ReasonCode.INCOME_EXCEEDS_THRESHOLD,
                factFields = fields,
                parameterValues = params + ("comparison" to "$income > $threshold"),
                explanation = "Monthly income $income fen exceeds threshold $threshold fen."
            )
        }
    }

    private fun evalLowIncomeCertificate(rule: RuleDef, facts: ApplicantFacts): RuleConclusion {
        val fields = listOf("lowIncomeCertificate")
        val required = rule.parameters.certificateType
        val params = mapOf("requiredCertificate" to (required ?: "unset"))
        val actual = facts.lowIncomeCertificate
        return if (required != null && actual != null && actual.equals(required, ignoreCase = true)) {
            RuleConclusion.Eligible(
                reasonCode = ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE,
                factFields = fields,
                parameterValues = params,
                explanation = "Applicant holds low-income certificate $actual which grants eligibility under local policy."
            )
        } else {
            RuleConclusion.NotMatched(
                factFields = fields,
                parameterValues = params,
                explanation = "Low-income certificate path requires certificate=$required (actual=$actual)."
            )
        }
    }
}
