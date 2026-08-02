package legalaid.seed

import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.Level
import legalaid.model.PolicyPack
import legalaid.model.RuleKind
import legalaid.model.RuleSpec

/**
 * Seed packs mirroring materials/policy-corpus.md. The corpus fixes IDs, effective dates,
 * precedence and reason codes; the national income threshold is not stated in the corpus
 * and is modelled as 200000 fen (documented in README as an assumption).
 */
object SeedData {

    val NATIONAL = PolicyPack(
        packId = "NAT-2026-01",
        level = Level.NATIONAL,
        jurisdiction = null,
        effectiveFrom = "2026-01-01",
        effectiveTo = null,
        precedence = 100,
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
                disabilityKinds = setOf(
                    DisabilityKind.VISION, DisabilityKind.HEARING, DisabilityKind.SPEECH,
                ),
                reasonEligible = "CRIMINAL_NOTICE_COVERED",
            ),
            RuleSpec(
                ruleId = "NAT-INCOME",
                ruleVersion = 1,
                kind = RuleKind.INCOME_THRESHOLD,
                thresholdFen = 200_000,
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
        rules = listOf(
            RuleSpec(
                ruleId = "LOC-RIVER-INCOME-2026-01",
                ruleVersion = 1,
                kind = RuleKind.INCOME_THRESHOLD,
                thresholdFen = 280_000,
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
                thresholdFen = 320_000,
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
     * Adversarial fixture (round 2): a local clause effective on the SAME date as the
     * national pack that attempts to NARROW notified criminal-defense coverage by
     * re-declaring it without VISION. Its precedence (150) keeps it below the local
     * threshold packs, so it is the active local pack only in 2026-01/02 — where tests
     * prove that even as the selected local pack it cannot revoke a national grant.
     */
    val LOCAL_NARROW_NOTICE = PolicyPack(
        packId = "LOC-RIVER-NARROW-2026-01",
        level = Level.LOCAL,
        jurisdiction = "RIVER_CITY",
        effectiveFrom = "2026-01-01",
        effectiveTo = null,
        precedence = 150,
        rules = listOf(
            RuleSpec(
                ruleId = "LOC-NARROW-CRIMINAL-NOTICE",
                ruleVersion = 1,
                kind = RuleKind.CRIMINAL_NOTICE_COVERAGE,
                // deliberately excludes VISION: an attempt to narrow national coverage
                disabilityKinds = setOf(DisabilityKind.HEARING, DisabilityKind.SPEECH),
                reasonEligible = "CRIMINAL_NOTICE_COVERED",
            ),
        ),
    )

    /** Baseline packs seeded automatically when the database is empty (corpus round 1). */
    val BASELINE = listOf(NATIONAL, LOCAL_RIVER_2026_01)

    /** Round-2 pack, imported later via the API or the `seed --all` command. */
    val ROUND_TWO = listOf(LOCAL_RIVER_2026_02)

    /** Everything the service demonstrates when seeded from scratch. */
    val ALL = BASELINE + ROUND_TWO + LOCAL_NARROW_NOTICE
}
