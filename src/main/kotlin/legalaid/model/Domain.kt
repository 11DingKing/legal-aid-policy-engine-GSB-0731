package legalaid.model

import kotlinx.serialization.Serializable
import java.time.LocalDate

/** Whether a policy pack is issued at national level or by a local jurisdiction. */
enum class Level { NATIONAL, LOCAL }

/** The kinds of rules the engine knows how to evaluate. */
enum class RuleKind {
    /** Notified criminal defense for specified disability kinds (corpus: NAT-CRIMINAL-NOTICE). */
    CRIMINAL_NOTICE_COVERAGE,

    /** Disabled applicant without fixed income is eligible, economic check waived (corpus: NAT-NO-INCOME). */
    NO_FIXED_INCOME_WAIVER,

    /** Compare monthly household income in fen against a threshold (corpus: NAT-INCOME + local thresholds). */
    INCOME_THRESHOLD,

    /** Holder of a listed low-income certificate is eligible (corpus: round-2 local pack). */
    LOW_INCOME_CERTIFICATE,
}

enum class DisabilityKind { VISION, HEARING, SPEECH, MOBILITY, INTELLECTUAL, MENTAL, MULTIPLE }

enum class CaseType { CRIMINAL_NOTICE, CIVIL, ADMINISTRATIVE }

enum class CertType { LOW_INCOME_A, LOW_INCOME_B, SUBSISTENCE_ALLOWANCE }

enum class StepOutcome { ELIGIBLE, NOT_MATCHED, INELIGIBLE, SKIPPED }

/**
 * One rule inside a policy pack. Reason codes are stable business identifiers and
 * are stored verbatim in decision snapshots.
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
    val reasonIneligible: String? = null,
)

/**
 * An immutable policy pack. Effective interval is half-open: [effectiveFrom, effectiveTo);
 * a null effectiveTo is open-ended. Dates are ISO-8601 (yyyy-MM-dd) strings.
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

    /** Half-open interval membership: active on effectiveFrom, inactive on effectiveTo. */
    fun isActiveOn(date: LocalDate): Boolean =
        !date.isBefore(from()) && (to() == null || date.isBefore(to()))
}

/** Validated applicant facts fed into the decision engine. */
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
 * One human-readable step of a decision trace. Each step cites the rule, its version,
 * the pack it came from, the precedence used, and the fact fields it inspected.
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

/** Which packs were considered at the decision date and why each was selected or skipped. */
@Serializable
data class PackSelection(
    val packId: String,
    val level: Level,
    val precedence: Int,
    val contentHash: String,
    val selected: Boolean,
    val note: String,
)

/** The outcome of a single engine run (before persistence). */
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
