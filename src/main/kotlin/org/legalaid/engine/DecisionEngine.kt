package org.legalaid.engine

import org.legalaid.domain.*
import org.legalaid.policy.PolicyRepository
import java.time.LocalDate

class NoApplicablePolicyException(val decisionDate: String) :
    RuntimeException("No applicable national policy is active at decision date $decisionDate (policy gap).")

data class DecisionOutcome(
    val result: DecisionResult,
    val reasonCode: ReasonCode,
    val trace: List<TraceEntry>,
    val policyVersions: List<PolicyVersionRef>
)

class DecisionEngine(private val policyRepo: PolicyRepository) {

    private val ruleTypePriority = listOf(
        RuleType.CRIMINAL_NOTICE,
        RuleType.NO_FIXED_INCOME_WAIVER,
        RuleType.LOW_INCOME_CERTIFICATE,
        RuleType.INCOME_THRESHOLD
    )

    fun activePolicyVersions(decisionDate: String, jurisdiction: String): List<PolicyVersionRef> {
        val activePacks = policyRepo.activePacksAt(decisionDate, jurisdiction)
        return activePacks.map {
            PolicyVersionRef(
                policyPackId = it.id,
                version = it.version,
                precedence = it.precedence,
                scope = it.scope,
                contentHash = it.contentHash
            )
        }.sortedByDescending { it.precedence }
    }

    fun decide(facts: ApplicantFacts, decisionDate: String): DecisionOutcome {
        val activePacks = policyRepo.activePacksAt(decisionDate, facts.jurisdiction)
        return decideWithPacks(facts, decisionDate, activePacks)
    }

    fun decideWithPacks(
        facts: ApplicantFacts,
        decisionDate: String,
        activePacks: List<PolicyPack>
    ): DecisionOutcome {
        val date = LocalDate.parse(decisionDate)

        val nationalPacks = activePacks.filter { it.scope == PolicyScope.NATIONAL }
        if (nationalPacks.none { coversDate(it, date) }) {
            throw NoApplicablePolicyException(decisionDate)
        }

        val orderedPacks = activePacks.sortedWith(
            compareByDescending<PolicyPack> { it.precedence }
                .thenBy { it.id }
        )

        val policyVersions = activePacks.map {
            PolicyVersionRef(
                policyPackId = it.id,
                version = it.version,
                precedence = it.precedence,
                scope = it.scope,
                contentHash = it.contentHash
            )
        }.sortedByDescending { it.precedence }

        val orderedRules = orderedPacks.flatMap { pack ->
            pack.rules.sortedBy { ruleTypePriority.indexOf(it.ruleType) }.map { pack to it }
        }

        val trace = mutableListOf<TraceEntry>()
        var waiverActive = false
        var step = 1

        for ((pack, rule) in orderedRules) {
            val conclusion = RuleEvaluator.evaluate(rule, facts, waiverActive)

            if (rule.ruleType == RuleType.NO_FIXED_INCOME_WAIVER && conclusion is RuleConclusion.Eligible) {
                waiverActive = true
            }

            trace += TraceEntry(
                step = step++,
                ruleId = rule.id,
                ruleType = rule.ruleType,
                policyPackId = pack.id,
                policyPackVersion = pack.version,
                precedence = pack.precedence,
                scope = pack.scope,
                matched = conclusion.matched,
                conclusion = conclusionLabel(conclusion),
                reasonCode = conclusion.reasonCode,
                factFields = conclusion.factFields,
                parameterValues = conclusion.parameterValues,
                explanation = conclusion.explanation
            )
        }

        val nationalGrants = trace.filter {
            it.matched && it.scope == PolicyScope.NATIONAL &&
                it.reasonCode in eligibleReasons()
        }
        val localGrants = trace.filter {
            it.matched && it.scope == PolicyScope.LOCAL &&
                it.reasonCode in eligibleReasons()
        }

        val incomeIneligibleEntry = trace
            .filter { it.matched && it.reasonCode == ReasonCode.INCOME_EXCEEDS_THRESHOLD }
            .maxByOrNull { it.precedence }

        val (result, reasonCode) = when {
            nationalGrants.isNotEmpty() -> {
                val winner = selectWinner(nationalGrants)
                DecisionResult.ELIGIBLE to winner.reasonCode!!
            }
            localGrants.isNotEmpty() -> {
                val winner = selectWinner(localGrants)
                DecisionResult.ELIGIBLE to winner.reasonCode!!
            }
            incomeIneligibleEntry != null -> {
                DecisionResult.INELIGIBLE to ReasonCode.INCOME_EXCEEDS_THRESHOLD
            }
            else -> {
                DecisionResult.INELIGIBLE to ReasonCode.NO_ELIGIBILITY_RULE_MATCHED
            }
        }

        return DecisionOutcome(result, reasonCode, trace, policyVersions)
    }

    private fun coversDate(pack: PolicyPack, date: LocalDate): Boolean {
        val from = LocalDate.parse(pack.effectiveFrom)
        val to = pack.effectiveTo?.let { LocalDate.parse(it) }
        return !date.isBefore(from) && (to == null || date.isBefore(to))
    }

    private fun eligibleReasons(): Set<ReasonCode> = setOf(
        ReasonCode.ECON_CHECK_WAIVED_NO_FIXED_INCOME,
        ReasonCode.CRIMINAL_NOTICE_COVERED,
        ReasonCode.INCOME_WITHIN_THRESHOLD,
        ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE
    )

    private fun selectWinner(entries: List<TraceEntry>): TraceEntry {
        return entries.maxWith(
            compareBy<TraceEntry> { it.precedence }
                .thenBy { -ruleTypePriority.indexOf(it.ruleType) }
        )
    }

    private fun conclusionLabel(c: RuleConclusion): String = when (c) {
        is RuleConclusion.Eligible -> "ELIGIBLE"
        is RuleConclusion.Ineligible -> "INELIGIBLE"
        is RuleConclusion.NotMatched -> "NOT_MATCHED"
        is RuleConclusion.Skipped -> "SKIPPED"
    }
}
