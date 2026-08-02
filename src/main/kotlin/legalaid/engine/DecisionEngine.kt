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

/** Raised when no national policy pack is active on the requested decision date. */
class NoActiveNationalPolicyException(val date: LocalDate) :
    RuntimeException("No national policy pack is active on $date")

/**
 * Deterministic eligibility engine.
 *
 * Precedence model:
 *  - Among packs of the same scope that overlap at the decision date, the one with the
 *    highest [PolicyPack.precedence] wins (ties broken by effectiveFrom, then packId).
 *  - A local pack may only BROADEN a national grant, never narrow it: if a national rule
 *    already grants eligibility, local rules are recorded as SKIPPED and cannot revoke it.
 *  - If the national level does not grant eligibility, active local rules are evaluated as
 *    broadening paths (certificate, higher income threshold).
 */
class DecisionEngine(private val contentHashOf: (PolicyPack) -> String) {

    fun decide(facts: ApplicantFacts, date: LocalDate, allPacks: List<PolicyPack>): DecisionOutcome {
        val national = selectPack(allPacks, Level.NATIONAL, jurisdiction = null, date)
            ?: throw NoActiveNationalPolicyException(date)
        val local = selectPack(allPacks, Level.LOCAL, facts.jurisdiction, date)

        val selection = packSelection(allPacks, facts.jurisdiction, date, national, local)

        val trace = mutableListOf<TraceStep>()
        var order = 0

        fun step(
            rule: RuleSpec,
            pack: PolicyPack,
            factFields: List<String>,
            outcome: StepOutcome,
            message: String,
        ): TraceStep {
            val s = TraceStep(
                order = ++order,
                ruleId = rule.ruleId,
                ruleVersion = rule.ruleVersion,
                packId = pack.packId,
                level = pack.level,
                precedence = pack.precedence,
                precedenceSource = PRECEDENCE_SOURCE,
                factFields = factFields,
                outcome = outcome,
                message = message,
            )
            trace += s
            return s
        }

        // ---- National level -------------------------------------------------
        val criminalNotice = national.rules.firstOrNull { it.kind == RuleKind.CRIMINAL_NOTICE_COVERAGE }
        if (criminalNotice != null) {
            val covered = facts.caseType == CaseType.CRIMINAL_NOTICE &&
                facts.disabilityKind != null &&
                facts.disabilityKind in criminalNotice.disabilityKinds
            if (covered) {
                step(
                    criminalNotice, national, listOf("caseType", "disabilityKind"), StepOutcome.ELIGIBLE,
                    "Notified criminal-defense case with disability kind ${facts.disabilityKind}, " +
                        "covered by ${criminalNotice.disabilityKinds}: eligible.",
                )
                skipRemaining(national, local, trace, ::step)
                return outcome(true, criminalNotice.reasonEligible, criminalNotice, national, null, trace, selection)
            }
            step(
                criminalNotice, national, listOf("caseType", "disabilityKind"), StepOutcome.NOT_MATCHED,
                "Requires caseType=CRIMINAL_NOTICE and disabilityKind in " +
                    "${criminalNotice.disabilityKinds}; actual caseType=${facts.caseType}, " +
                    "disabilityKind=${facts.disabilityKind}.",
            )
        }

        val waiver = national.rules.firstOrNull { it.kind == RuleKind.NO_FIXED_INCOME_WAIVER }
        if (waiver != null) {
            val waived = facts.disabilityKind != null && !facts.fixedIncome
            if (waived) {
                step(
                    waiver, national, listOf("disabilityKind", "fixedIncome"), StepOutcome.ELIGIBLE,
                    "Disabled applicant (kind=${facts.disabilityKind}) without fixed income: " +
                        "eligible, economic-status verification waived.",
                )
                skipRemaining(national, local, trace, ::step)
                return outcome(true, waiver.reasonEligible, waiver, national, null, trace, selection)
            }
            step(
                waiver, national, listOf("disabilityKind", "fixedIncome"), StepOutcome.NOT_MATCHED,
                "Requires a disability and fixedIncome=false; actual disabilityKind=" +
                    "${facts.disabilityKind}, fixedIncome=${facts.fixedIncome}.",
            )
        }

        // ---- National income threshold --------------------------------------
        // All national rules are evaluated before any local broadening path, so a local
        // pack can never override (narrow or preempt) a result the national level grants.
        val natThreshold = national.rules.firstOrNull { it.kind == RuleKind.INCOME_THRESHOLD }
        val locThreshold = local?.rules?.firstOrNull { it.kind == RuleKind.INCOME_THRESHOLD }
        val natLimit = natThreshold?.thresholdFen
        val locLimit = locThreshold?.thresholdFen

        if (natThreshold != null && natLimit != null && facts.monthlyIncomeFen <= natLimit) {
            step(
                natThreshold, national, listOf("monthlyIncomeFen"), StepOutcome.ELIGIBLE,
                "Monthly income ${facts.monthlyIncomeFen} fen is within national threshold " +
                    "$natLimit fen: eligible.",
            )
            local?.rules?.forEach { rule ->
                step(
                    rule, local, listOf("monthlyIncomeFen"), StepOutcome.SKIPPED,
                    "National grant already established; local rules may broaden but never narrow " +
                        "a national eligibility result.",
                )
            }
            return outcome(true, natThreshold.reasonEligible, natThreshold, national, natLimit, trace, selection)
        }
        if (natThreshold != null) {
            step(
                natThreshold, national, listOf("monthlyIncomeFen"), StepOutcome.NOT_MATCHED,
                "Monthly income ${facts.monthlyIncomeFen} fen exceeds national threshold $natLimit fen.",
            )
        }

        // ---- Local broadening: extended criminal-notice coverage -------------
        // A local CRIMINAL_NOTICE_COVERAGE rule may only ADD covered disability kinds.
        // It can never remove a kind the national rule covers: when the national rule
        // already granted coverage this point is unreachable, and the local rule is
        // traced as SKIPPED by skipRemaining with an explicit "cannot narrow" message.
        val localNotice = local?.rules?.firstOrNull { it.kind == RuleKind.CRIMINAL_NOTICE_COVERAGE }
        if (local != null && localNotice != null) {
            val covered = facts.caseType == CaseType.CRIMINAL_NOTICE &&
                facts.disabilityKind != null &&
                facts.disabilityKind in localNotice.disabilityKinds
            if (covered) {
                step(
                    localNotice, local, listOf("caseType", "disabilityKind"), StepOutcome.ELIGIBLE,
                    "Local pack ${local.packId} extends notified criminal-defense coverage to " +
                        "${localNotice.disabilityKinds}: eligible (local broadening).",
                )
                skipRemaining(national, local, trace, ::step)
                return outcome(true, localNotice.reasonEligible, localNotice, local, null, trace, selection)
            }
            step(
                localNotice, local, listOf("caseType", "disabilityKind"), StepOutcome.NOT_MATCHED,
                "Local notice coverage requires disabilityKind in ${localNotice.disabilityKinds}; " +
                    "actual caseType=${facts.caseType}, disabilityKind=${facts.disabilityKind}. " +
                    "Note: a local clause can only broaden, never narrow, national coverage.",
            )
        }

        // ---- Local broadening: certificate ----------------------------------
        val certificate = local?.rules?.firstOrNull { it.kind == RuleKind.LOW_INCOME_CERTIFICATE }
        if (local != null && certificate != null) {
            val held = facts.certificates.intersect(certificate.certificates)
            if (held.isNotEmpty()) {
                step(
                    certificate, local, listOf("certificates"), StepOutcome.ELIGIBLE,
                    "Applicant holds ${held.joinToString()} accepted by local pack ${local.packId}: " +
                        "eligible (local broadening).",
                )
                skipRemaining(national, local, trace, ::step, skipCertificate = true)
                return outcome(true, certificate.reasonEligible, certificate, local, null, trace, selection)
            }
            step(
                certificate, local, listOf("certificates"), StepOutcome.NOT_MATCHED,
                "Requires one of ${certificate.certificates}; applicant certificates=${facts.certificates}.",
            )
        }

        // ---- Local broadening: higher income threshold -----------------------

        if (locThreshold != null && locLimit != null && facts.monthlyIncomeFen <= locLimit) {
            step(
                locThreshold, local!!, listOf("monthlyIncomeFen"), StepOutcome.ELIGIBLE,
                "Monthly income ${facts.monthlyIncomeFen} fen is within local threshold $locLimit fen " +
                    "of pack ${local.packId}: eligible (local broadening of national level).",
            )
            return outcome(true, locThreshold.reasonEligible, locThreshold, local, locLimit, trace, selection)
        }
        if (locThreshold != null && locLimit != null) {
            step(
                locThreshold, local!!, listOf("monthlyIncomeFen"), StepOutcome.NOT_MATCHED,
                "Monthly income ${facts.monthlyIncomeFen} fen also exceeds local threshold $locLimit fen.",
            )
        }

        // ---- Nothing granted --------------------------------------------------
        val binding = listOfNotNull(natLimit, locLimit).maxOrNull()
        val decisiveRule = when {
            locLimit != null && locLimit == binding && locThreshold != null -> locThreshold to local!!
            natThreshold != null -> natThreshold to national
            else -> throw NoActiveNationalPolicyException(date) // packs without income rules cannot refuse
        }
        val reason = decisiveRule.first.reasonIneligible ?: "INCOME_EXCEEDS_THRESHOLD"
        val explanation = if (binding != null) {
            "Monthly income ${facts.monthlyIncomeFen} fen exceeds the most permissive active " +
                "threshold $binding fen: not eligible."
        } else {
            "No rule granted eligibility."
        }
        return DecisionOutcome(
            eligible = false,
            reasonCode = reason,
            decisiveRuleId = decisiveRule.first.ruleId,
            decisiveRuleVersion = decisiveRule.first.ruleVersion,
            decisivePackId = decisiveRule.second.packId,
            appliedThresholdFen = binding,
            explanation = explanation,
            trace = trace,
            packSelection = selection,
        )
    }

    private fun outcome(
        eligible: Boolean,
        reason: String,
        rule: RuleSpec,
        pack: PolicyPack,
        threshold: Long?,
        trace: List<TraceStep>,
        selection: List<PackSelection>,
    ) = DecisionOutcome(
        eligible = eligible,
        reasonCode = reason,
        decisiveRuleId = rule.ruleId,
        decisiveRuleVersion = rule.ruleVersion,
        decisivePackId = pack.packId,
        appliedThresholdFen = threshold,
        explanation = trace.last { it.outcome == StepOutcome.ELIGIBLE }.message,
        trace = trace,
        packSelection = selection,
    )

    /** Mark every rule that no longer influences the outcome as SKIPPED for a complete trace. */
    private fun skipRemaining(
        national: PolicyPack,
        local: PolicyPack?,
        trace: List<TraceStep>,
        step: (RuleSpec, PolicyPack, List<String>, StepOutcome, String) -> TraceStep,
        skipCertificate: Boolean = false,
    ) {
        val tracedRuleIds = trace.map { it.ruleId }.toHashSet()
        national.rules.filter { it.ruleId !in tracedRuleIds }.forEach {
            step(it, national, listOf("monthlyIncomeFen"), StepOutcome.SKIPPED,
                "Eligibility already established by a higher-priority national rule; not evaluated.")
        }
        local?.rules?.forEach { rule ->
            if (skipCertificate && rule.kind == RuleKind.LOW_INCOME_CERTIFICATE) return@forEach
            val message = if (rule.kind == RuleKind.CRIMINAL_NOTICE_COVERAGE) {
                "Local criminal-notice clause cannot narrow the coverage already granted by the " +
                    "national rule; not applied."
            } else {
                "Eligibility already established; local rules may broaden but never narrow an existing grant."
            }
            step(rule, local, emptyList(), StepOutcome.SKIPPED, message)
        }
    }

    private fun selectPack(
        packs: List<PolicyPack>,
        level: Level,
        jurisdiction: String?,
        date: LocalDate,
    ): PolicyPack? = packs
        .filter { it.level == level && (level == Level.NATIONAL || it.jurisdiction == jurisdiction) }
        .filter { it.isActiveOn(date) }
        .maxWithOrNull(compareBy({ it.precedence }, { it.effectiveFrom }, { it.packId }))

    private fun packSelection(
        packs: List<PolicyPack>,
        jurisdiction: String,
        date: LocalDate,
        national: PolicyPack,
        local: PolicyPack?,
    ): List<PackSelection> = packs
        .sortedWith(compareBy({ it.level }, { it.jurisdiction ?: "" }, { it.packId }))
        .map { pack ->
            val hash = contentHashOf(pack)
            when {
                pack.level == Level.LOCAL && pack.jurisdiction != jurisdiction ->
                    PackSelection(pack.packId, pack.level, pack.precedence, hash, false,
                        "Different jurisdiction ${pack.jurisdiction}; applicant jurisdiction is $jurisdiction.")
                !pack.isActiveOn(date) ->
                    PackSelection(pack.packId, pack.level, pack.precedence, hash, false,
                        "Not active on $date (effective interval [${pack.effectiveFrom}, ${pack.effectiveTo ?: "open"})).")
                pack.packId == national.packId || pack.packId == local?.packId ->
                    PackSelection(pack.packId, pack.level, pack.precedence, hash, true,
                        "Active on $date; selected with precedence ${pack.precedence}.")
                else ->
                    PackSelection(pack.packId, pack.level, pack.precedence, hash, false,
                        "Active on $date but superseded by a higher-precedence overlapping pack.")
            }
        }

    companion object {
        const val PRECEDENCE_SOURCE =
            "pack 'precedence' field; among overlapping active packs of the same scope the highest value wins"
    }
}
