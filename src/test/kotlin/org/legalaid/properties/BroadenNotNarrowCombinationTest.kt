package org.legalaid.properties

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.forAll
import org.legalaid.domain.*
import org.legalaid.newTestEnv
import org.legalaid.policy.PolicyImportException
import org.legalaid.policy.Seed
import java.time.LocalDate

class BroadenNotNarrowCombinationTest : StringSpec({

    fun arbDateAround(min: LocalDate, max: LocalDate): Arb<LocalDate> {
        val minDay = min.toEpochDay()
        val maxDay = max.toEpochDay()
        return Arb.long(minDay, maxDay).map { LocalDate.ofEpochDay(it) }
    }

    "combination: every active local income threshold is >= national baseline across all dates" {
        val env = newTestEnv()
        val engine = env.engine

        forAll(arbDateAround(LocalDate.of(2026, 1, 1), LocalDate.of(2030, 12, 31))) { date ->
            val versions = engine.activePolicyVersions(date.toString(), Seed.JURISDICTION_RIVER)
            val national = versions.filter { it.scope == PolicyScope.NATIONAL }
            val locals = versions.filter { it.scope == PolicyScope.LOCAL }
            if (national.isNotEmpty()) {
                val activePacks = env.policyRepo.activePacksAt(date.toString(), Seed.JURISDICTION_RIVER)
                val thresholds = activePacks.flatMap { pack ->
                    pack.rules.filter { it.ruleType == RuleType.INCOME_THRESHOLD }
                        .mapNotNull { it.parameters.thresholdFen }
                }
                thresholds.all { it >= Seed.NATIONAL_BASELINE_THRESHOLD } shouldBe true
            }
            true
        }
        env.close()
    }

    "combination: income within national baseline is always eligible regardless of local packs or date" {
        val env = newTestEnv()
        val engine = env.engine
        forAll(
            Arb.long(0L, Seed.NATIONAL_BASELINE_THRESHOLD),
            arbDateAround(LocalDate.of(2026, 1, 1), LocalDate.of(2030, 12, 31))
        ) { income, date ->
            val facts = ApplicantFacts(
                applicationId = "PROP-COMBO",
                jurisdiction = Seed.JURISDICTION_RIVER,
                disabilityKind = "MOBILITY",
                hasDisability = true,
                fixedIncome = true,
                monthlyIncomeFen = income,
                caseType = "CIVIL"
            )
            val outcome = engine.decide(facts, date.toString())
            outcome.result shouldBe DecisionResult.ELIGIBLE
            true
        }
        env.close()
    }

    "combination: VISION criminal-notice is always eligible across all dates and all incomes" {
        val env = newTestEnv()
        val engine = env.engine
        forAll(
            Arb.long(0L, 100_000_000L),
            arbDateAround(LocalDate.of(2026, 1, 1), LocalDate.of(2030, 12, 31))
        ) { income, date ->
            val facts = ApplicantFacts(
                applicationId = "PROP-VISION",
                jurisdiction = Seed.JURISDICTION_RIVER,
                disabilityKind = "VISION",
                hasDisability = true,
                fixedIncome = true,
                monthlyIncomeFen = income,
                caseType = "CRIMINAL_NOTICE"
            )
            val outcome = engine.decide(facts, date.toString())
            outcome.result shouldBe DecisionResult.ELIGIBLE
            outcome.reasonCode shouldBe ReasonCode.CRIMINAL_NOTICE_COVERED
            true
        }
        env.close()
    }

    "combination: any local pack attempting to remove a nationally covered disability kind is rejected" {
        val env = newTestEnv()
        val nationalKinds = listOf(DisabilityKind.VISION, DisabilityKind.HEARING, DisabilityKind.SPEECH)
        val removableKinds = Arb.of(nationalKinds)

        forAll(removableKinds) { removed ->
            val remaining = nationalKinds - removed
            val narrowing = PolicyPack(
                id = "LOC-NARROW-$removed",
                version = 0,
                scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER,
                precedence = 500,
                effectiveFrom = "2026-01-01",
                effectiveTo = null,
                succeeds = null,
                rules = listOf(
                    RuleDef(
                        "NARROW",
                        RuleType.CRIMINAL_NOTICE,
                        RuleParameters(
                            coveredDisabilityKinds = remaining,
                            coveredCaseTypes = listOf(CaseType.CRIMINAL_NOTICE)
                        )
                    )
                ),
                importedAt = "",
                contentHash = ""
            )
            val ex = runCatching { env.policyRepo.importPack(narrowing) }.exceptionOrNull()
            (ex is PolicyImportException) shouldBe true
            true
        }
        env.close()
    }

    "combination: a broadening local criminal pack can add kinds but never removes national ones" {
        val env = newTestEnv()
        val engine = env.engine

        env.policyRepo.importPack(
            PolicyPack(
                id = "LOC-BROADEN-ALL",
                version = 0,
                scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER,
                precedence = 500,
                effectiveFrom = "2026-01-01",
                effectiveTo = null,
                succeeds = null,
                rules = listOf(
                    RuleDef(
                        "BROADEN",
                        RuleType.CRIMINAL_NOTICE,
                        RuleParameters(
                            coveredDisabilityKinds = listOf(
                                DisabilityKind.VISION,
                                DisabilityKind.HEARING,
                                DisabilityKind.SPEECH,
                                DisabilityKind.MOBILITY,
                                DisabilityKind.INTELLECTUAL
                            ),
                            coveredCaseTypes = listOf(CaseType.CRIMINAL_NOTICE)
                        )
                    )
                ),
                importedAt = "",
                contentHash = ""
            )
        )

        forAll(
            Arb.of(
                listOf(
                    DisabilityKind.VISION,
                    DisabilityKind.HEARING,
                    DisabilityKind.SPEECH,
                    DisabilityKind.MOBILITY,
                    DisabilityKind.INTELLECTUAL
                )
            ),
            Arb.long(Seed.NATIONAL_BASELINE_THRESHOLD + 1, 100_000_000L)
        ) { kind, income ->
            val facts = ApplicantFacts(
                applicationId = "PROP-BROADEN-$kind",
                jurisdiction = Seed.JURISDICTION_RIVER,
                disabilityKind = kind.name,
                hasDisability = true,
                fixedIncome = true,
                monthlyIncomeFen = income,
                caseType = "CRIMINAL_NOTICE"
            )
            val outcome = engine.decide(facts, "2026-06-01")
            outcome.result shouldBe DecisionResult.ELIGIBLE
            outcome.reasonCode shouldBe ReasonCode.CRIMINAL_NOTICE_COVERED
            true
        }
        env.close()
    }

    "combination: LOC-RIVER-2026-02 threshold is monotonic (v1 280000 then v2 320000), never decreases across boundary" {
        val env = newTestEnv()
        val engine = env.engine

        fun activeThreshold(date: String): Long? {
            val packs = env.policyRepo.activePacksAt(date, Seed.JURISDICTION_RIVER)
            return packs.flatMap { p ->
                p.rules.filter { it.ruleType == RuleType.INCOME_THRESHOLD }
                    .mapNotNull { it.parameters.thresholdFen }
            }.maxOrNull()
        }

        val before = activeThreshold("2026-08-31")
        val after = activeThreshold("2026-09-01")
        (before!! >= Seed.NATIONAL_BASELINE_THRESHOLD) shouldBe true
        (after!! >= before) shouldBe true
        after shouldBe 320000L

        forAll(arbDateAround(LocalDate.of(2026, 3, 1), LocalDate.of(2027, 12, 31))) { date ->
            val t = activeThreshold(date.toString())
            (t == null || t >= Seed.NATIONAL_BASELINE_THRESHOLD) shouldBe true
            true
        }
        env.close()
    }

    "combination: LOW_INCOME_A grant on or after 2026-09-01 cannot be overridden by any income excess" {
        val env = newTestEnv()
        val engine = env.engine
        forAll(Arb.long(1_000_000L, 100_000_000L)) { income ->
            val facts = ApplicantFacts(
                applicationId = "PROP-CERT",
                jurisdiction = Seed.JURISDICTION_RIVER,
                disabilityKind = "MOBILITY",
                hasDisability = true,
                fixedIncome = true,
                monthlyIncomeFen = income,
                caseType = "CIVIL",
                lowIncomeCertificate = "LOW_INCOME_A"
            )
            val before = engine.decide(facts, "2026-08-31")
            val after = engine.decide(facts.copy(applicationId = "PROP-CERT-A"), "2026-09-01")
            before.result shouldBe DecisionResult.INELIGIBLE
            after.result shouldBe DecisionResult.ELIGIBLE
            after.reasonCode shouldBe ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE
            true
        }
        env.close()
    }
})
