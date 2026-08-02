package legalaid.model

import kotlinx.serialization.Serializable
import java.time.LocalDate

/** Whether a policy pack is issued at the national or a local (jurisdictional) level. */
@Serializable
enum class Level { NATIONAL, LOCAL }

/** Kind of legal-aid case an applicant is asking help with. */
@Serializable
enum class CaseType { CRIMINAL_NOTICE, CIVIL, ADMINISTRATIVE }

/** Recognised disability categories. */
@Serializable
enum class DisabilityKind { VISION, HEARING, SPEECH, MOBILITY, INTELLECTUAL, MENTAL, MULTIPLE }

/** Certificates an applicant may hold that a policy can key eligibility on. */
@Serializable
enum class CertType { LOW_INCOME_A, LOW_INCOME_B, SUBSISTENCE_ALLOWANCE }

/** The behaviour a rule implements. Rules are evaluated in a fixed order per pack level. */
@Serializable
enum class RuleKind {
    /** Notified criminal-defense coverage for a set of disability kinds. */
    CRIMINAL_NOTICE_COVERAGE,

    /** Economic-status verification waived for a disabled applicant without fixed income. */
    NO_FIXED_INCOME_WAIVER,

    /** Compare monthly household income against a threshold. */
    INCOME_THRESHOLD,

    /** A held low-income certificate grants eligibility regardless of income. */
    LOW_INCOME_CERTIFICATE,
}

/** Outcome of evaluating a single rule while producing the human-readable trace. */
@Serializable
enum class StepOutcome { ELIGIBLE, NOT_MATCHED, INELIGIBLE, SKIPPED }

/**
 * A single rule inside a policy pack. [ruleVersion] lets the same [ruleId] evolve across pack
 * revisions while every decision trace still cites the exact version that was applied.
 */
@Serializable
data class RuleSpec(
    val ruleId: String,
    val ruleVersion: Int,
    val kind: RuleKind,
    val disabilityKinds: Set<DisabilityKind> = emptySet(),
    val thresholdFen: Long? = null,
    val certificates: Set<CertType> = emptySet(),
    val reasonEligible: String,
    val reasonIneligible: String = reasonEligible,
)

/**
 * An immutable, versioned bundle of rules. Effective dates use half-open intervals
 * `[effectiveFrom, effectiveTo)`; a null [effectiveTo] is open-ended. [precedence] orders
 * packs of the same level when several are active on the decision date (higher wins).
 */
@Serializable
data class PolicyPack(
    val packId: String,
    val level: Level,
    val jurisdiction: String? = null,
    val effectiveFrom: String,
    val effectiveTo: String? = null,
    val precedence: Int,
    val supersedes: String? = null,
    val rules: List<RuleSpec>,
) {
    fun from(): LocalDate = LocalDate.parse(effectiveFrom)
    fun to(): LocalDate? = effectiveTo?.let(LocalDate::parse)

    /** Half-open membership: from <= date < to (to == null means open-ended). */
    fun isActiveOn(date: LocalDate): Boolean {
        if (date.isBefore(from())) return false
        val end = to() ?: return true
        return date.isBefore(end)
    }
}

/** Normalised applicant facts the engine reasons over. */
@Serializable
data class ApplicantFacts(
    val applicantId: String,
    val jurisdiction: String,
    val caseType: CaseType,
    val disabilityKind: DisabilityKind? = null,
    val fixedIncome: Boolean,
    val monthlyIncomeFen: Long,
    val certificates: Set<CertType> = emptySet(),
)

/**
 * One line of the readable decision trace. Every step is traceable back to the fact fields it
 * examined, the pack/rule/version that produced it and where its precedence came from.
 */
@Serializable
data class TraceStep(
    val order: Int,
    val ruleId: String,
    val ruleVersion: Int,
    val packId: String,
    val level: Level,
    val precedence: Int,
    val precedenceSource: String,
    val factFields: List<String>,
    val outcome: StepOutcome,
    val message: String,
)

/** Records why each active pack of a level was (not) selected on the decision date. */
@Serializable
data class PackSelection(
    val packId: String,
    val level: Level,
    val precedence: Int,
    val contentHash: String,
    val selected: Boolean,
    val note: String,
)

/** Pure result of an engine evaluation, before it is wrapped into a persisted snapshot. */
@Serializable
data class DecisionOutcome(
    val eligible: Boolean,
    val reasonCode: String,
    val decisiveRuleId: String,
    val decisiveRuleVersion: Int,
    val decisivePackId: String,
    val appliedThresholdFen: Long? = null,
    val explanation: String,
    val trace: List<TraceStep>,
    val packSelection: List<PackSelection>,
)
