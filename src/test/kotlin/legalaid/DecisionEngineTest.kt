package legalaid

import legalaid.engine.DecisionEngine
import legalaid.engine.NoActiveNationalPolicyException
import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.Level
import legalaid.model.PolicyPack
import legalaid.model.RuleKind
import legalaid.model.RuleSpec
import legalaid.model.StepOutcome
import legalaid.seed.SeedData
import legalaid.support.AppJson
import legalaid.support.Hashing
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DecisionEngineTest {

    private val engine = DecisionEngine { pack ->
        Hashing.sha256(AppJson.instance.encodeToString(PolicyPack.serializer(), pack))
    }

    private val allPacks = listOf(SeedData.NATIONAL, SeedData.LOCAL_RIVER_2026_01, SeedData.LOCAL_RIVER_2026_02)

    private fun facts(
        applicantId: String = "APP-X",
        caseType: CaseType = CaseType.CIVIL,
        disabilityKind: DisabilityKind? = DisabilityKind.MOBILITY,
        fixedIncome: Boolean = true,
        income: Long = 0,
        certs: Set<CertType> = emptySet(),
        jurisdiction: String = "RIVER_CITY",
    ) = ApplicantFacts(applicantId, jurisdiction, caseType, disabilityKind, fixedIncome, income, certs)

    @Test
    fun `APP-101 national criminal notice coverage wins over local precedence`() {
        val out = engine.decide(
            facts("APP-101", CaseType.CRIMINAL_NOTICE, DisabilityKind.HEARING, true, 600_000),
            LocalDate.of(2026, 6, 1),
            allPacks,
        )
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", out.decisiveRuleId)
        assertEquals(1, out.decisiveRuleVersion)
        assertEquals("NAT-2026-01", out.decisivePackId)
        // decisive step cites the fact fields it used
        val decisive = out.trace.first { it.outcome == StepOutcome.ELIGIBLE }
        assertTrue(decisive.factFields.containsAll(listOf("caseType", "disabilityKind")))
        // local rules recorded but never allowed to narrow the national grant
        assertTrue(out.trace.any { it.level == Level.LOCAL && it.outcome == StepOutcome.SKIPPED })
        assertTrue(out.trace.all { it.precedenceSource.contains("precedence") })
    }

    @Test
    fun `APP-102 no fixed income waives economic verification`() {
        val out = engine.decide(
            facts("APP-102", CaseType.CIVIL, DisabilityKind.MOBILITY, false, 0),
            LocalDate.of(2026, 6, 1),
            allPacks,
        )
        assertTrue(out.eligible)
        assertEquals("ECON_CHECK_WAIVED_NO_FIXED_INCOME", out.reasonCode)
        assertEquals("NAT-NO-INCOME", out.decisiveRuleId)
        assertEquals(null, out.appliedThresholdFen)
    }

    @Test
    fun `APP-103 exceeds 280000 on 2026-08-31 but eligible from 2026-09-01 under round-2 pack`() {
        val f = facts("APP-103", CaseType.CIVIL, DisabilityKind.MOBILITY, true, 300_000)
        val before = engine.decide(f, LocalDate.of(2026, 8, 31), allPacks)
        assertFalse(before.eligible)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", before.reasonCode)
        assertEquals(280_000, before.appliedThresholdFen)
        assertEquals("LOC-RIVER-2026-01", before.decisivePackId)

        val after = engine.decide(f, LocalDate.of(2026, 9, 1), allPacks)
        assertTrue(after.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", after.reasonCode)
        assertEquals(320_000, after.appliedThresholdFen)
        assertEquals("LOC-RIVER-2026-02", after.decisivePackId)
        // overlap between LOC-RIVER-2026-01 and -02 on 2026-09-01 is resolved by precedence
        val skipped = after.packSelection.first { it.packId == "LOC-RIVER-2026-01" }
        assertFalse(skipped.selected)
        assertTrue(skipped.note.contains("higher-precedence"))
    }

    @Test
    fun `half-open boundary at local pack start 2026-03-01`() {
        val f = facts(caseType = CaseType.CIVIL, disabilityKind = DisabilityKind.MOBILITY, fixedIncome = true, income = 250_000)
        val inactive = engine.decide(f, LocalDate.of(2026, 2, 28), allPacks)
        assertFalse(inactive.eligible) // only national 200000 applies
        assertEquals(200_000, inactive.appliedThresholdFen)
        val active = engine.decide(f, LocalDate.of(2026, 3, 1), allPacks)
        assertTrue(active.eligible) // local 280000 now applies
        assertEquals("LOC-RIVER-2026-01", active.decisivePackId)
    }

    @Test
    fun `income exactly equal to threshold is within`() {
        val f = facts(caseType = CaseType.CIVIL, disabilityKind = DisabilityKind.MOBILITY, fixedIncome = true, income = 280_000)
        val out = engine.decide(f, LocalDate.of(2026, 8, 31), allPacks)
        assertTrue(out.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", out.reasonCode)
    }

    @Test
    fun `local pack may not narrow a national grant`() {
        val strictLocal = SeedData.LOCAL_RIVER_2026_01.copy(
            packId = "LOC-RIVER-STRICT",
            rules = listOf(
                RuleSpec("LOC-STRICT-INCOME", 1, RuleKind.INCOME_THRESHOLD, thresholdFen = 100_000,
                    reasonEligible = "INCOME_WITHIN_THRESHOLD", reasonIneligible = "INCOME_EXCEEDS_THRESHOLD"),
            ),
        )
        val f = facts(caseType = CaseType.CIVIL, disabilityKind = DisabilityKind.MOBILITY, fixedIncome = true, income = 150_000)
        val out = engine.decide(f, LocalDate.of(2026, 6, 1), listOf(SeedData.NATIONAL, strictLocal))
        assertTrue(out.eligible) // 150000 <= national 200000
        assertEquals("NAT-2026-01", out.decisivePackId)
        assertEquals("INCOME_WITHIN_THRESHOLD", out.reasonCode)
    }

    @Test
    fun `round-2 low-income certificate grants eligibility regardless of income`() {
        val f = facts(
            caseType = CaseType.CIVIL, disabilityKind = DisabilityKind.MOBILITY,
            fixedIncome = true, income = 9_999_999, certs = setOf(CertType.LOW_INCOME_A),
        )
        val out = engine.decide(f, LocalDate.of(2026, 9, 1), allPacks)
        assertTrue(out.eligible)
        assertEquals("LOCAL_LOW_INCOME_CERTIFICATE", out.reasonCode)
        assertEquals("LOC-RIVER-CERT-2026-02", out.decisiveRuleId)

        // certificate path did not exist before the round-2 pack became effective
        val before = engine.decide(f, LocalDate.of(2026, 8, 31), allPacks)
        assertFalse(before.eligible)
    }

    @Test
    fun `waiver requires a disability`() {
        val f = facts(disabilityKind = null, fixedIncome = false, income = 999_999)
        val out = engine.decide(f, LocalDate.of(2026, 6, 1), allPacks)
        assertFalse(out.eligible)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", out.reasonCode)
    }

    @Test
    fun `criminal notice requires the notified-defense case type`() {
        val f = facts(caseType = CaseType.CIVIL, disabilityKind = DisabilityKind.HEARING, fixedIncome = true, income = 600_000)
        val out = engine.decide(f, LocalDate.of(2026, 6, 1), allPacks)
        assertFalse(out.eligible) // civil case with hearing disability does not get notice coverage
    }

    @Test
    fun `date before any national pack raises no-active-policy`() {
        assertThrows<NoActiveNationalPolicyException> {
            engine.decide(facts(), LocalDate.of(2025, 12, 31), allPacks)
        }
    }

    @Test
    fun `applicant in another jurisdiction falls back to national rules only`() {
        val f = facts(jurisdiction = "OTHER_CITY", income = 250_000)
        val out = engine.decide(f, LocalDate.of(2026, 6, 1), allPacks)
        assertFalse(out.eligible)
        assertEquals(200_000, out.appliedThresholdFen)
        val localRow = out.packSelection.first { it.packId == "LOC-RIVER-2026-01" }
        assertFalse(localRow.selected)
        assertTrue(localRow.note.contains("jurisdiction"))
    }

    @Test
    fun `local clause effective the same day as national rule cannot narrow vision notice coverage`() {
        // 2026-02-01: the narrow pack IS the selected local pack (threshold packs start 2026-03-01)
        val packs = listOf(SeedData.NATIONAL, SeedData.LOCAL_NARROW_NOTICE)
        val date = LocalDate.of(2026, 2, 1)
        val out = engine.decide(
            facts("APP-N1", CaseType.CRIMINAL_NOTICE, DisabilityKind.VISION, true, 600_000),
            date, packs,
        )
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", out.decisiveRuleId)
        assertEquals("NAT-2026-01", out.decisivePackId)
        // the narrow pack was active and selected for the local scope...
        assertTrue(out.packSelection.first { it.packId == "LOC-RIVER-NARROW-2026-01" }.selected)
        // ...yet its narrowing clause is traced as not applied
        val narrowStep = out.trace.first { it.ruleId == "LOC-NARROW-CRIMINAL-NOTICE" }
        assertEquals(StepOutcome.SKIPPED, narrowStep.outcome)
        assertTrue(narrowStep.message.contains("cannot narrow"))
    }

    @Test
    fun `hearing notice coverage is unaffected by the narrow clause too`() {
        val packs = listOf(SeedData.NATIONAL, SeedData.LOCAL_NARROW_NOTICE)
        val out = engine.decide(
            facts("APP-N2", CaseType.CRIMINAL_NOTICE, DisabilityKind.HEARING, true, 600_000),
            LocalDate.of(2026, 2, 1), packs,
        )
        assertTrue(out.eligible)
        assertEquals("NAT-2026-01", out.decisivePackId)
    }

    @Test
    fun `local notice clause may broaden to kinds the national rule does not cover`() {
        val broad = SeedData.LOCAL_NARROW_NOTICE.copy(
            packId = "LOC-RIVER-BROAD-2026-01",
            rules = listOf(
                RuleSpec(
                    "LOC-BROAD-CRIMINAL-NOTICE", 1, RuleKind.CRIMINAL_NOTICE_COVERAGE,
                    disabilityKinds = setOf(DisabilityKind.MOBILITY),
                    reasonEligible = "LOCAL_CRIMINAL_NOTICE_COVERED",
                ),
            ),
        )
        val out = engine.decide(
            facts(caseType = CaseType.CRIMINAL_NOTICE, disabilityKind = DisabilityKind.MOBILITY, fixedIncome = true, income = 9_999_999),
            LocalDate.of(2026, 2, 1),
            listOf(SeedData.NATIONAL, broad),
        )
        assertTrue(out.eligible)
        assertEquals("LOCAL_CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("LOC-RIVER-BROAD-2026-01", out.decisivePackId)
    }

    @Test
    fun `narrow clause loses local scope to higher precedence threshold pack from 2026-03-01`() {
        val packs = listOf(SeedData.NATIONAL, SeedData.LOCAL_RIVER_2026_01, SeedData.LOCAL_NARROW_NOTICE)
        val out = engine.decide(facts(income = 250_000), LocalDate.of(2026, 6, 1), packs)
        assertTrue(out.eligible)
        assertEquals("LOC-RIVER-2026-01", out.decisivePackId)
        val narrowRow = out.packSelection.first { it.packId == "LOC-RIVER-NARROW-2026-01" }
        assertFalse(narrowRow.selected)
        assertTrue(narrowRow.note.contains("higher-precedence"))
    }

    @Test
    fun `trace cites rule version and precedence for every step`() {
        val out = engine.decide(
            facts(caseType = CaseType.CIVIL, disabilityKind = DisabilityKind.MOBILITY, fixedIncome = true, income = 300_000),
            LocalDate.of(2026, 8, 31),
            allPacks,
        )
        assertTrue(out.trace.isNotEmpty())
        out.trace.forEachIndexed { i, s ->
            assertEquals(i + 1, s.order)
            assertTrue(s.ruleVersion >= 1)
            assertTrue(s.precedence > 0)
            assertTrue(s.packId.isNotBlank())
            assertTrue(s.message.isNotBlank())
        }
    }
}
