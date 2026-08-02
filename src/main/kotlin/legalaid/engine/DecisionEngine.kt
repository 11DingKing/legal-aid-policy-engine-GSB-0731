package legalaid.engine

import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.DecisionOutcome
import legalaid.model.Level
import legalaid.model.PackSelection
import legalaid.model.PolicyPack
import legalaid.model.RuleKind
import legalaid.model.RuleSpec
import legalaid.model.StepOutcome
import legalaid.model.TraceStep
import java.time.LocalDate

/** Thrown when no national policy pack is active on the requested date (national is mandatory). */
class NoActiveNationalPolicyException(val date: LocalDate) :
    RuntimeException("no active national policy on $date")

/**
 * Pure, side-effect-free eligibility engine.
 *
 * Design invariants enforced here:
 *  - **Half-open dates**: a pack applies on `date` iff `from <= date < to` (open-ended if no `to`).
 *  - **Precedence**: at most one pack per scope (national; local-for-jurisdiction) is *selected* —
 *    the highest-precedence pack active on the date.
 *  - **Local may broaden, never narrow**: national rules are evaluated first; local rules can only
 *    turn an ineligible national result into eligible (criminal-notice union, higher income
 *    threshold, certificate path). They can never revoke an eligibility a national rule granted.
 *  - **Deterministic reason codes** come from the matched rule, and every [TraceStep] cites the
 *    fact fields it read plus the pack/rule/version/precedence that produced it.
 */
class DecisionEngine(private val contentHashOf: (PolicyPack) -> String) {

    fun decide(facts: ApplicantFacts, date: LocalDate, allPacks: List<PolicyPack>): DecisionOutcome {
        val national = selectPack(allPacks, Level.NATIONAL, null, date)
            ?: throw NoActiveNationalPolicyException(date)
        val local = selectPack(allPacks, Level.LOCAL, facts.jurisdiction, date)
        val packSelection = packSelection(allPacks, facts.jurisdiction, date, national, local)

        val trace = mutableListOf<TraceStep>()
        var order = 0
        fun step(
            rule: RuleSpec,
            pack: PolicyPack,
            fields: List<String>,
            outcome: StepOutcome,
            message: String,
        ): TraceStep {
            val s = TraceStep(
                order = order++,
                ruleId = rule.ruleId,
                ruleVersion = rule.ruleVersion,
                packId = pack.packId,
                level = pack.level,
                precedence = pack.precedence,
                precedenceSource = PRECEDENCE_SOURCE,
                factFields = fields,
                outcome = outcome,
                message = message,
            )
            trace += s
            return s
        }

        fun ruleOf(pack: PolicyPack?, kind: RuleKind): RuleSpec? =
            pack?.rules?.firstOrNull { it.kind == kind }

        // National rule first, then the local one, so locals can only broaden a prior result.
        fun packRules(kind: RuleKind): List<Pair<PolicyPack, RuleSpec>> = listOfNotNull(
            ruleOf(national, kind)?.let { national to it },
            local?.let { l -> ruleOf(l, kind)?.let { l to it } },
        )

        // ---- Priority 1: criminal-notice coverage (national first, then local broadening). ----
        val criminalFields = listOf("caseType", "disabilityKind")
        val isNotice = facts.caseType == CaseType.CRIMINAL_NOTICE
        for ((pack, rule) in packRules(RuleKind.CRIMINAL_NOTICE_COVERAGE)) {
            val covers = isNotice && facts.disabilityKind != null && facts.disabilityKind in rule.disabilityKinds
            if (covers) {
                step(rule, pack, criminalFields, StepOutcome.ELIGIBLE,
                    "Disability ${facts.disabilityKind} is covered for notified criminal defense.")
                return outcome(true, rule.reasonEligible, rule, pack, null, trace, packSelection)
            }
            // We only reach a local clause when the national rule did not already grant coverage,
            // so a local clause here can only ever fail to broaden — it can never narrow a grant.
            val why = when {
                !isNotice -> "Case type ${facts.caseType} is not notified criminal defense; clause not applicable."
                facts.disabilityKind == null -> "No disability recorded; criminal-notice coverage not applicable."
                pack.level == Level.LOCAL ->
                    "Disability ${facts.disabilityKind} is outside this local clause's covered kinds; " +
                        "local clauses may only broaden national notice coverage, never narrow it."
                else -> "Disability ${facts.disabilityKind} is outside the national clause's covered kinds."
            }
            step(rule, pack, criminalFields, StepOutcome.NOT_MATCHED, why)
        }

        // ---- Priority 2: no-fixed-income waiver (requires a disability). ----
        val waiverFields = listOf("disabilityKind", "fixedIncome")
        for ((pack, rule) in packRules(RuleKind.NO_FIXED_INCOME_WAIVER)) {
            val matches = facts.disabilityKind != null && !facts.fixedIncome
            if (matches) {
                step(rule, pack, waiverFields, StepOutcome.ELIGIBLE,
                    "Disabled applicant without fixed income; economic-status verification waived.")
                return outcome(true, rule.reasonEligible, rule, pack, null, trace, packSelection)
            }
            val why = if (facts.disabilityKind == null)
                "Waiver requires a disability; none recorded."
            else "Applicant has fixed income; waiver not applicable."
            step(rule, pack, waiverFields, StepOutcome.NOT_MATCHED, why)
        }

        // ---- Priority 3: low-income certificate path. ----
        val certFields = listOf("certificates")
        for ((pack, rule) in packRules(RuleKind.LOW_INCOME_CERTIFICATE)) {
            val held = rule.certificates.any { it in facts.certificates }
            if (held) {
                step(rule, pack, certFields, StepOutcome.ELIGIBLE,
                    "Applicant holds a qualifying low-income certificate.")
                return outcome(true, rule.reasonEligible, rule, pack, null, trace, packSelection)
            }
            step(rule, pack, certFields, StepOutcome.NOT_MATCHED,
                "No qualifying low-income certificate held.")
        }

        // ---- Priority 4 (terminal): income threshold. Local threshold overrides but never narrows. ----
        val natIncome = ruleOf(national, RuleKind.INCOME_THRESHOLD)
        val locIncome = ruleOf(local, RuleKind.INCOME_THRESHOLD)
        val incomeFields = listOf("monthlyIncomeFen")
        if (natIncome == null && locIncome == null) {
            // No income rule anywhere and nothing granted: ineligible with a stable, explicit reason.
            return outcome(
                false, "NO_RULE_GRANTED", national.rules.first(), national, null, trace, packSelection,
                overrideExplanation = "No rule granted eligibility.",
            )
        }
        val natWithin = natIncome != null && facts.monthlyIncomeFen <= natIncome.thresholdFen!!
        // The effective threshold is the local one when present (it overrides the national number),
        // otherwise the national one. A local threshold may raise eligibility but can never revoke a
        // grant the national threshold already made (the "broaden, never narrow" guarantee).
        val effIncome = locIncome ?: natIncome!!
        val effPack = if (locIncome != null) local!! else national
        val effWithin = facts.monthlyIncomeFen <= effIncome.thresholdFen!!

        return when {
            effWithin -> {
                step(effIncome, effPack, incomeFields, StepOutcome.ELIGIBLE,
                    "Income ${facts.monthlyIncomeFen} fen is within threshold ${effIncome.thresholdFen} fen.")
                outcome(true, effIncome.reasonEligible, effIncome, effPack, effIncome.thresholdFen, trace, packSelection)
            }
            natWithin -> {
                // Local threshold would exclude the applicant, but the national grant stands.
                if (locIncome != null) {
                    step(locIncome, local!!, incomeFields, StepOutcome.NOT_MATCHED,
                        "Local threshold ${locIncome.thresholdFen} fen would narrow the national grant; not applied.")
                }
                step(natIncome!!, national, incomeFields, StepOutcome.ELIGIBLE,
                    "Income ${facts.monthlyIncomeFen} fen is within national threshold ${natIncome.thresholdFen} fen.")
                outcome(true, natIncome.reasonEligible, natIncome, national, natIncome.thresholdFen, trace, packSelection)
            }
            else -> {
                step(effIncome, effPack, incomeFields, StepOutcome.INELIGIBLE,
                    "Income ${facts.monthlyIncomeFen} fen exceeds threshold ${effIncome.thresholdFen} fen.")
                outcome(false, effIncome.reasonIneligible, effIncome, effPack, effIncome.thresholdFen, trace, packSelection)
            }
        }
    }

    private fun outcome(
        eligible: Boolean,
        reasonCode: String,
        rule: RuleSpec,
        pack: PolicyPack,
        appliedThresholdFen: Long?,
        trace: List<TraceStep>,
        packSelection: List<PackSelection>,
        overrideExplanation: String? = null,
    ): DecisionOutcome {
        val explanation = overrideExplanation ?: if (eligible) {
            "Eligible: rule ${rule.ruleId} v${rule.ruleVersion} of pack ${pack.packId} " +
                "(${pack.level}) granted eligibility [$reasonCode]."
        } else {
            "Ineligible: rule ${rule.ruleId} v${rule.ruleVersion} of pack ${pack.packId} " +
                "(${pack.level}) [$reasonCode]. No higher-priority rule granted eligibility."
        }
        return DecisionOutcome(
            eligible = eligible,
            reasonCode = reasonCode,
            decisiveRuleId = rule.ruleId,
            decisiveRuleVersion = rule.ruleVersion,
            decisivePackId = pack.packId,
            appliedThresholdFen = appliedThresholdFen,
            explanation = explanation,
            trace = trace,
            packSelection = packSelection,
        )
    }

    /** Highest-precedence pack of [level] active on [date], scoped to [jurisdiction] for locals. */
    private fun selectPack(
        packs: List<PolicyPack>,
        level: Level,
        jurisdiction: String?,
        date: LocalDate,
    ): PolicyPack? = packs
        .filter { it.level == level && it.isActiveOn(date) }
        .filter { level == Level.NATIONAL || it.jurisdiction == jurisdiction }
        .sortedWith(
            compareByDescending<PolicyPack> { it.precedence }
                .thenByDescending { it.from() }
                .thenBy { it.packId },
        )
        .firstOrNull()

    private fun packSelection(
        packs: List<PolicyPack>,
        jurisdiction: String,
        date: LocalDate,
        national: PolicyPack,
        local: PolicyPack?,
    ): List<PackSelection> = packs
        .filter { it.isActiveOn(date) }
        .filter { it.level == Level.NATIONAL || it.jurisdiction == jurisdiction }
        .sortedWith(
            compareBy<PolicyPack> { it.level }
                .thenByDescending { it.precedence }
                .thenBy { it.packId },
        )
        .map { pack ->
            val selected = pack.packId == national.packId || pack.packId == local?.packId
            val note = when {
                selected -> "selected as highest-precedence active ${pack.level} pack in scope on $date"
                pack.level == Level.NATIONAL ->
                    "not selected; lower precedence than national pack ${national.packId}"
                else ->
                    "not selected; lower precedence than local pack ${local?.packId} in $jurisdiction"
            }
            PackSelection(
                packId = pack.packId,
                level = pack.level,
                precedence = pack.precedence,
                contentHash = contentHashOf(pack),
                selected = selected,
                note = note,
            )
        }

    companion object {
        const val PRECEDENCE_SOURCE =
            "pack 'precedence' field; among overlapping active packs of the same scope the highest value wins"
    }
}
