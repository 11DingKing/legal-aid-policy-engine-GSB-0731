package org.legalaid.properties

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.forAll
import org.legalaid.domain.*
import org.legalaid.newTestEnv
import org.legalaid.policy.PolicyImportException
import org.legalaid.policy.Seed
import java.time.LocalDate

fun arbLocalDate(min: LocalDate, max: LocalDate): Arb<LocalDate> {
    val minDay = min.toEpochDay()
    val maxDay = max.toEpochDay()
    return Arb.long(minDay, maxDay).map { LocalDate.ofEpochDay(it) }
}

class HalfOpenIntervalPropertyTest : StringSpec({

    "half-open interval: pack active exactly when from <= date < to" {
        val env = newTestEnv()
        val repo = env.policyRepo

        val from = LocalDate.of(2030, 1, 1)
        val to = LocalDate.of(2030, 6, 1)

        repo.importPack(
            PolicyPack(
                id = "PROP-BOUNDED", version = 0, scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER, precedence = 500,
                effectiveFrom = from.toString(), effectiveTo = to.toString(),
                succeeds = null, rules = listOf(
                    RuleDef("PROP-THRESH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 500000L))
                ),
                importedAt = "", contentHash = ""
            )
        )

        forAll(arbLocalDate(LocalDate.of(2029, 1, 1), LocalDate.of(2031, 12, 31))) { date ->
            val active = repo.activePacksAt(date.toString(), Seed.JURISDICTION_RIVER)
                .any { it.id == "PROP-BOUNDED" }
            val expected = !date.isBefore(from) && date.isBefore(to)
            active shouldBe expected
            true
        }
        env.close()
    }

    "boundary: effectiveFrom inclusive, effectiveTo exclusive" {
        val env = newTestEnv()
        val repo = env.policyRepo
        val from = LocalDate.of(2031, 3, 1)
        val to = LocalDate.of(2031, 9, 1)
        repo.importPack(
            PolicyPack(
                id = "PROP-BOUND", version = 0, scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER, precedence = 510,
                effectiveFrom = from.toString(), effectiveTo = to.toString(),
                succeeds = null, rules = listOf(
                    RuleDef("PROP-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 500000L))
                ),
                importedAt = "", contentHash = ""
            )
        )
        val isActive = { d: LocalDate ->
            repo.activePacksAt(d.toString(), Seed.JURISDICTION_RIVER).any { it.id == "PROP-BOUND" }
        }
        isActive(from) shouldBe true
        isActive(from.minusDays(1)) shouldBe false
        isActive(to.minusDays(1)) shouldBe true
        isActive(to) shouldBe false
        env.close()
    }

    "open-ended pack stays active for all dates after effectiveFrom" {
        val env = newTestEnv()
        val repo = env.policyRepo
        val from = LocalDate.of(2032, 1, 1)
        repo.importPack(
            PolicyPack(
                id = "PROP-OPEN", version = 0, scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER, precedence = 520,
                effectiveFrom = from.toString(), effectiveTo = null,
                succeeds = null, rules = listOf(
                    RuleDef("PROP-OP", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 500000L))
                ),
                importedAt = "", contentHash = ""
            )
        )
        forAll(arbLocalDate(LocalDate.of(2032, 1, 1), LocalDate.of(2099, 12, 31))) { date ->
            repo.activePacksAt(date.toString(), Seed.JURISDICTION_RIVER)
                .any { it.id == "PROP-OPEN" } shouldBe true
            true
        }
        env.close()
    }
})

class BroadenNotNarrowPropertyTest : StringSpec({

    fun incomeOnlyFacts(income: Long, appId: String = "PROP") = ApplicantFacts(
        applicationId = appId,
        jurisdiction = Seed.JURISDICTION_RIVER,
        disabilityKind = "MOBILITY",
        hasDisability = true,
        fixedIncome = true,
        monthlyIncomeFen = income,
        caseType = "CIVIL"
    )

    "local threshold cannot narrow national eligibility on any date after local activation" {
        val env = newTestEnv()
        val engine = env.engine

        forAll(Arb.long(0L, 1_000_000L), arbLocalDate(LocalDate.of(2026, 3, 1), LocalDate.of(2030, 12, 31))) { income, date ->
            val outcome = engine.decide(incomeOnlyFacts(income), date.toString())
            if (income <= Seed.NATIONAL_BASELINE_THRESHOLD) {
                outcome.result shouldBe DecisionResult.ELIGIBLE
                outcome.reasonCode shouldBe ReasonCode.INCOME_WITHIN_THRESHOLD
            }
            true
        }
        env.close()
    }

    "effective threshold is always max of national and local (broadening direction)" {
        val env = newTestEnv()
        val engine = env.engine

        data class Case(val date: String, val expectedThreshold: Long)
        val cases = listOf(
            Case("2026-02-15", Seed.NATIONAL_BASELINE_THRESHOLD),
            Case("2026-08-31", 280000L),
            Case("2026-09-01", 320000L)
        )

        forAll(Arb.long(0L, 1_000_000L)) { income ->
            cases.forEach { c ->
                val outcome = engine.decide(incomeOnlyFacts(income), c.date)
                val thresholdEntry = outcome.trace
                    .filter { it.ruleType == RuleType.INCOME_THRESHOLD && it.matched }
                    .maxByOrNull { it.precedence }
                val threshold = thresholdEntry?.parameterValues?.get("thresholdFen")?.toLong()
                if (income <= c.expectedThreshold) {
                    outcome.result shouldBe DecisionResult.ELIGIBLE
                } else {
                    outcome.result shouldBe DecisionResult.INELIGIBLE
                }
                if (threshold != null) {
                    (threshold >= Seed.NATIONAL_BASELINE_THRESHOLD) shouldBe true
                }
            }
            true
        }
        env.close()
    }

    "national criminal-notice eligibility can never be narrowed by local income ineligibility" {
        val env = newTestEnv()
        val engine = env.engine

        forAll(Arb.long(0L, 10_000_000L), arbLocalDate(LocalDate.of(2026, 3, 1), LocalDate.of(2030, 12, 31))) { income, date ->
            val facts = ApplicantFacts(
                applicationId = "PROP-CRIM",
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

    "a freshly imported higher threshold broadens but never narrows prior eligibility" {
        val env = newTestEnv()
        val repo = env.policyRepo
        val engine = env.engine

        repo.importPack(
            PolicyPack(
                id = "LOC-RIVER-2030", version = 0, scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER, precedence = 300,
                effectiveFrom = "2030-01-01", effectiveTo = null,
                succeeds = "LOC-RIVER-2026-02",
                rules = listOf(
                    RuleDef("LOC-RIVER-2030-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 500000L))
                ),
                importedAt = "", contentHash = ""
            )
        )

        forAll(Arb.long(0L, 1_000_000L)) { income ->
            val before = engine.decide(incomeOnlyFacts(income, "BEFORE"), "2026-09-01")
            val after = engine.decide(incomeOnlyFacts(income, "AFTER"), "2030-06-01")

            if (before.result == DecisionResult.ELIGIBLE) {
                after.result shouldBe DecisionResult.ELIGIBLE
            }
            if (income in 320001L..500000L) {
                before.result shouldBe DecisionResult.INELIGIBLE
                after.result shouldBe DecisionResult.ELIGIBLE
            }
            true
        }
        env.close()
    }

    "import rejects a local threshold that narrows the national baseline" {
        val env = newTestEnv()
        val narrowing = PolicyPack(
            id = "LOC-NARROW", version = 0, scope = PolicyScope.LOCAL,
            jurisdiction = Seed.JURISDICTION_RIVER, precedence = 400,
            effectiveFrom = "2031-01-01", effectiveTo = null,
            succeeds = null,
            rules = listOf(
                RuleDef("LOC-NARROW-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 50000L))
            ),
            importedAt = "", contentHash = ""
        )
        val ex = runCatching { env.policyRepo.importPack(narrowing) }.exceptionOrNull()
        (ex is PolicyImportException) shouldBe true
        env.close()
    }
})
