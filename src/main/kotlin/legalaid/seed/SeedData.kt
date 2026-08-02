package legalaid.seed

import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.Level
import legalaid.model.PolicyPack
import legalaid.model.RuleKind
import legalaid.model.RuleSpec

/**
 * Canonical policy corpus from `materials/policy-corpus.md`. Stable IDs, effective dates,
 * precedence and reason codes are fixed here so tests and seed imports stay traceable.
 *
 * - [BASELINE]: national + the initial River City local pack (round 1).
 * - [ROUND_TWO]: the succeeding River City pack (higher threshold + certificate path).
 * - [ALL]: baseline + round two + a deliberately narrowing local clause used to prove that
 *   locals can never narrow a national grant.
 */
object SeedData {
    val NATIONAL = PolicyPack(
        packId = "NAT-2026-01",
        level = Level.NATIONAL,
        jurisdiction = null,
        effectiveFrom = "2026-01-01",
        effectiveTo = null,
        precedence = 100,
        supersedes = null,
        rules = listOf(
            RuleSpec(
                ruleId = "NAT-NO-INCOME",
                ruleVersion = 1,
                kind = RuleKind.NO_FIXED_INCOME_WAIVER,
                reasonEligible = "ECON_CHECK_WAIVED_NO_FIXED_INCOME",
            ),
            RuleSpec(
                ruleId = "NAT-CRIMINAL-NOTICE",
                ruleVersion = 1,
                kind = RuleKind.CRIMINAL_NOTICE_COVERAGE,
                disabilityKinds = setOf(DisabilityKind.VISION, DisabilityKind.HEARING, DisabilityKind.SPEECH),
                reasonEligible = "CRIMINAL_NOTICE_COVERED",
            ),
            RuleSpec(
                ruleId = "NAT-INCOME",
                ruleVersion = 1,
                kind = RuleKind.INCOME_THRESHOLD,
                thresholdFen = 200000L,
                reasonEligible = "INCOME_WITHIN_THRESHOLD",
                reasonIneligible = "INCOME_EXCEEDS_THRESHOLD",
            ),
        ),
    )

    val LOCAL_RIVER_2026_01 = PolicyPack(
        packId = "LOC-RIVER-2026-01",
        level = Level.LOCAL,
        jurisdiction = "RIVER_CITY",
        effectiveFrom = "2026-03-01",
        effectiveTo = null,
        precedence = 200,
        supersedes = null,
        rules = listOf(
            RuleSpec(
                ruleId = "LOC-RIVER-INCOME-2026-01",
                ruleVersion = 1,
                kind = RuleKind.INCOME_THRESHOLD,
                thresholdFen = 280000L,
                reasonEligible = "INCOME_WITHIN_THRESHOLD",
                reasonIneligible = "INCOME_EXCEEDS_THRESHOLD",
            ),
        ),
    )

    val LOCAL_RIVER_2026_02 = PolicyPack(
        packId = "LOC-RIVER-2026-02",
        level = Level.LOCAL,
        jurisdiction = "RIVER_CITY",
        effectiveFrom = "2026-09-01",
        effectiveTo = null,
        precedence = 210,
        supersedes = "LOC-RIVER-2026-01",
        rules = listOf(
            RuleSpec(
                ruleId = "LOC-RIVER-INCOME-2026-02",
                ruleVersion = 1,
                kind = RuleKind.INCOME_THRESHOLD,
                thresholdFen = 320000L,
                reasonEligible = "INCOME_WITHIN_THRESHOLD",
                reasonIneligible = "INCOME_EXCEEDS_THRESHOLD",
            ),
            RuleSpec(
                ruleId = "LOC-RIVER-CERT-2026-02",
                ruleVersion = 1,
                kind = RuleKind.LOW_INCOME_CERTIFICATE,
                certificates = setOf(CertType.LOW_INCOME_A),
                reasonEligible = "LOCAL_LOW_INCOME_CERTIFICATE",
            ),
        ),
    )

    /**
     * A local clause active from national day one that *tries* to narrow criminal-notice coverage
     * to HEARING/SPEECH only (dropping VISION). Lower precedence than the threshold packs so it
     * only ever appears in scope early on; used to prove locals can never narrow a national grant.
     */
    val LOCAL_NARROW_NOTICE = PolicyPack(
        packId = "LOC-RIVER-NARROW-2026-01",
        level = Level.LOCAL,
        jurisdiction = "RIVER_CITY",
        effectiveFrom = "2026-01-01",
        effectiveTo = null,
        precedence = 150,
        supersedes = null,
        rules = listOf(
            RuleSpec(
                ruleId = "LOC-NARROW-CRIMINAL-NOTICE",
                ruleVersion = 1,
                kind = RuleKind.CRIMINAL_NOTICE_COVERAGE,
                disabilityKinds = setOf(DisabilityKind.HEARING, DisabilityKind.SPEECH),
                reasonEligible = "CRIMINAL_NOTICE_COVERED",
            ),
        ),
    )

    val BASELINE: List<PolicyPack> = listOf(NATIONAL, LOCAL_RIVER_2026_01)
    val ROUND_TWO: List<PolicyPack> = listOf(LOCAL_RIVER_2026_02)
    val ALL: List<PolicyPack> = BASELINE + ROUND_TWO + LOCAL_NARROW_NOTICE
}
