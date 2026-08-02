package org.legalaid.policy

import org.legalaid.domain.*

object Seed {

    const val NATIONAL_PACK_ID = "NAT-2026-01"
    const val LOCAL_PACK_V1 = "LOC-RIVER-2026-01"
    const val LOCAL_PACK_V2 = "LOC-RIVER-2026-02"
    const val JURISDICTION_RIVER = "RIVER_CITY"

    const val NATIONAL_BASELINE_THRESHOLD = 200000L

    fun nationalPack(): PolicyPack = PolicyPack(
        id = NATIONAL_PACK_ID,
        version = 0,
        scope = PolicyScope.NATIONAL,
        jurisdiction = null,
        precedence = 100,
        effectiveFrom = "2026-01-01",
        effectiveTo = null,
        succeeds = null,
        rules = listOf(
            RuleDef(
                id = "NAT-NO-INCOME",
                ruleType = RuleType.NO_FIXED_INCOME_WAIVER
            ),
            RuleDef(
                id = "NAT-CRIMINAL-NOTICE",
                ruleType = RuleType.CRIMINAL_NOTICE,
                parameters = RuleParameters(
                    coveredDisabilityKinds = listOf(
                        DisabilityKind.VISION,
                        DisabilityKind.HEARING,
                        DisabilityKind.SPEECH
                    ),
                    coveredCaseTypes = listOf(CaseType.CRIMINAL_NOTICE)
                )
            ),
            RuleDef(
                id = "NAT-INCOME",
                ruleType = RuleType.INCOME_THRESHOLD,
                parameters = RuleParameters(thresholdFen = NATIONAL_BASELINE_THRESHOLD)
            )
        ),
        importedAt = "",
        contentHash = ""
    )

    fun localPackV1(): PolicyPack = PolicyPack(
        id = LOCAL_PACK_V1,
        version = 0,
        scope = PolicyScope.LOCAL,
        jurisdiction = JURISDICTION_RIVER,
        precedence = 200,
        effectiveFrom = "2026-03-01",
        effectiveTo = null,
        succeeds = null,
        rules = listOf(
            RuleDef(
                id = "LOC-RIVER-THRESHOLD-01",
                ruleType = RuleType.INCOME_THRESHOLD,
                parameters = RuleParameters(thresholdFen = 280000L)
            )
        ),
        importedAt = "",
        contentHash = ""
    )

    fun localPackV2(): PolicyPack = PolicyPack(
        id = LOCAL_PACK_V2,
        version = 0,
        scope = PolicyScope.LOCAL,
        jurisdiction = JURISDICTION_RIVER,
        precedence = 210,
        effectiveFrom = "2026-09-01",
        effectiveTo = null,
        succeeds = LOCAL_PACK_V1,
        rules = listOf(
            RuleDef(
                id = "LOC-RIVER-THRESHOLD-02",
                ruleType = RuleType.INCOME_THRESHOLD,
                parameters = RuleParameters(thresholdFen = 320000L)
            ),
            RuleDef(
                id = "LOC-RIVER-CERT-02",
                ruleType = RuleType.LOW_INCOME_CERTIFICATE,
                parameters = RuleParameters(certificateType = "LOW_INCOME_A")
            )
        ),
        importedAt = "",
        contentHash = ""
    )

    fun allSeedPacks(): List<PolicyPack> = listOf(nationalPack(), localPackV1(), localPackV2())

    fun seedIfEmpty(repo: PolicyRepository) {
        if (!repo.hasAnyPacks()) {
            allSeedPacks().forEach { repo.importPack(it) }
        }
    }
}
