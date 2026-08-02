package legalaid

import legalaid.engine.DecisionEngine
import legalaid.engine.NoActiveNationalPolicyException
import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.PolicyPack
import legalaid.seed.SeedData
import legalaid.support.AppJson
import legalaid.support.Hashing
import kotlinx.serialization.encodeToString
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows

class DecisionEngineTest {
    private val engine = DecisionEngine { Hashing.sha256(AppJson.instance.encodeToString(it)) }
    private val allPacks: List<PolicyPack> = SeedData.ALL

    private fun facts(
        jurisdiction: String,
        caseType: CaseType,
        disabilityKind: DisabilityKind?,
        fixedIncome: Boolean,
        monthlyIncomeFen: Long,
        certificates: Set<CertType> = emptySet(),
        applicantId: String = "APP",
    ) = ApplicantFacts(applicantId, jurisdiction, caseType, disabilityKind, fixedIncome, monthlyIncomeFen, certificates)

    @Test
    fun `APP-101 national criminal notice coverage wins over local precedence`() {
        val f = facts("RIVER_CITY", CaseType.CRIMINAL_NOTICE, DisabilityKind.HEARING, true, 600000)
        val out = engine.decide(f, LocalDate.parse("2026-09-15"), allPacks)
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", out.decisiveRuleId)
        assertEquals("NAT-2026-01", out.decisivePackId)
    }

    @Test
    fun `local pack may not narrow a national grant`() {
        // Vision is covered nationally but dropped by the narrow local clause; national must win.
        val f = facts("RIVER_CITY", CaseType.CRIMINAL_NOTICE, DisabilityKind.VISION, true, 600000)
        val out = engine.decide(f, LocalDate.parse("2026-02-01"), allPacks)
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", out.decisiveRuleId)
    }

    @Test
    fun `local notice clause may broaden to kinds the national rule does not cover`() {
        val broaden = SeedData.NATIONAL.copy() // baseline national
        val localBroaden = PolicyPack(
            packId = "LOC-BROADEN", level = legalaid.model.Level.LOCAL, jurisdiction = "RIVER_CITY",
            effectiveFrom = "2026-01-01", precedence = 300,
            rules = listOf(
                legalaid.model.RuleSpec(
                    ruleId = "LOC-BROADEN-NOTICE", ruleVersion = 1,
                    kind = legalaid.model.RuleKind.CRIMINAL_NOTICE_COVERAGE,
                    disabilityKinds = setOf(DisabilityKind.MOBILITY),
                    reasonEligible = "CRIMINAL_NOTICE_COVERED",
                ),
            ),
        )
        val packs = listOf(broaden, localBroaden)
        val f = facts("RIVER_CITY", CaseType.CRIMINAL_NOTICE, DisabilityKind.MOBILITY, true, 900000)
        val out = engine.decide(f, LocalDate.parse("2026-06-01"), packs)
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("LOC-BROADEN-NOTICE", out.decisiveRuleId)
    }

    @Test
    fun `waiver requires a disability`() {
        // No disability, no fixed income, high income: waiver must not apply -> income path (exceeds).
        val f = facts("OTHER_CITY", CaseType.CIVIL, null, false, 999999)
        val out = engine.decide(f, LocalDate.parse("2026-06-01"), allPacks)
        assertFalse(out.eligible)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", out.reasonCode)
    }

    @Test
    fun `APP-102 no fixed income waives economic verification`() {
        val f = facts("RIVER_CITY", CaseType.CIVIL, DisabilityKind.MOBILITY, false, 999999)
        val out = engine.decide(f, LocalDate.parse("2026-06-01"), allPacks)
        assertTrue(out.eligible)
        assertEquals("ECON_CHECK_WAIVED_NO_FIXED_INCOME", out.reasonCode)
        assertEquals("NAT-NO-INCOME", out.decisiveRuleId)
    }

    @Test
    fun `date before any national pack raises no-active-policy`() {
        val f = facts("RIVER_CITY", CaseType.CIVIL, DisabilityKind.MOBILITY, true, 100000)
        assertThrows<NoActiveNationalPolicyException> {
            engine.decide(f, LocalDate.parse("2025-12-31"), allPacks)
        }
    }

    @Test
    fun `half-open boundary at local pack start 2026-03-01`() {
        // On 2026-02-28 the local threshold (280000) is not yet active -> national 200000 applies.
        val f = facts("RIVER_CITY", CaseType.CIVIL, null, true, 250000)
        val before = engine.decide(f, LocalDate.parse("2026-02-28"), allPacks)
        assertFalse(before.eligible)
        assertEquals("NAT-INCOME", before.decisiveRuleId)
        // On 2026-03-01 the local threshold is active -> 250000 within 280000.
        val onStart = engine.decide(f, LocalDate.parse("2026-03-01"), allPacks)
        assertTrue(onStart.eligible)
        assertEquals("LOC-RIVER-INCOME-2026-01", onStart.decisiveRuleId)
    }

    @Test
    fun `narrow clause loses local scope to higher precedence threshold pack from 2026-03-01`() {
        // From 2026-03-01 the local income pack (prec 200) outranks the narrow clause (prec 150)
        // for the LOCAL income scope, but criminal-notice still resolves via national coverage.
        val f = facts("RIVER_CITY", CaseType.CIVIL, null, true, 270000)
        val out = engine.decide(f, LocalDate.parse("2026-03-01"), allPacks)
        assertTrue(out.eligible)
        assertEquals("LOC-RIVER-INCOME-2026-01", out.decisiveRuleId)
    }

    @Test
    fun `trace cites rule version and precedence for every step`() {
        val f = facts("RIVER_CITY", CaseType.CIVIL, null, true, 270000)
        val out = engine.decide(f, LocalDate.parse("2026-03-01"), allPacks)
        assertTrue(out.trace.isNotEmpty())
        out.trace.forEach { step ->
            assertTrue(step.ruleId.isNotBlank())
            assertTrue(step.ruleVersion >= 1)
            assertTrue(step.packId.isNotBlank())
            assertTrue(step.precedence >= 0)
            assertTrue(step.precedenceSource.isNotBlank())
            assertTrue(step.factFields.isNotEmpty())
        }
    }

    @Test
    fun `round-2 low-income certificate grants eligibility regardless of income`() {
        val packs = SeedData.BASELINE + SeedData.ROUND_TWO
        val f = facts("RIVER_CITY", CaseType.CIVIL, null, true, 5_000_000, setOf(CertType.LOW_INCOME_A))
        val out = engine.decide(f, LocalDate.parse("2026-09-15"), packs)
        assertTrue(out.eligible)
        assertEquals("LOCAL_LOW_INCOME_CERTIFICATE", out.reasonCode)
        assertEquals("LOC-RIVER-CERT-2026-02", out.decisiveRuleId)
    }

    @Test
    fun `applicant in another jurisdiction falls back to national rules only`() {
        val f = facts("OTHER_CITY", CaseType.CIVIL, null, true, 250000)
        val out = engine.decide(f, LocalDate.parse("2026-06-01"), allPacks)
        // Only national 200000 applies -> 250000 exceeds.
        assertFalse(out.eligible)
        assertEquals("NAT-INCOME", out.decisiveRuleId)
        assertTrue(out.packSelection.none { it.selected && it.level == legalaid.model.Level.LOCAL })
    }

    @Test
    fun `hearing notice coverage is unaffected by the narrow clause too`() {
        val f = facts("RIVER_CITY", CaseType.CRIMINAL_NOTICE, DisabilityKind.HEARING, true, 600000)
        val out = engine.decide(f, LocalDate.parse("2026-02-01"), allPacks)
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", out.decisiveRuleId)
    }

    @Test
    fun `criminal notice requires the notified-defense case type`() {
        // Vision + civil case: notice coverage should not apply; falls to income (exceeds).
        val f = facts("OTHER_CITY", CaseType.CIVIL, DisabilityKind.VISION, true, 999999)
        val out = engine.decide(f, LocalDate.parse("2026-06-01"), allPacks)
        assertFalse(out.eligible)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", out.reasonCode)
    }

    @Test
    fun `income exactly equal to threshold is within`() {
        val f = facts("OTHER_CITY", CaseType.CIVIL, null, true, 200000)
        val out = engine.decide(f, LocalDate.parse("2026-06-01"), allPacks)
        assertTrue(out.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", out.reasonCode)
        assertEquals(200000L, out.appliedThresholdFen)
    }

    @Test
    fun `APP-103 exceeds 280000 on 2026-08-31 but eligible from 2026-09-01 under round-2 pack`() {
        val packs = SeedData.BASELINE + SeedData.ROUND_TWO
        val f = facts("RIVER_CITY", CaseType.CIVIL, DisabilityKind.MOBILITY, true, 300000)
        val on0831 = engine.decide(f, LocalDate.parse("2026-08-31"), packs)
        assertFalse(on0831.eligible)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", on0831.reasonCode)
        assertEquals(280000L, on0831.appliedThresholdFen)
        val on0901 = engine.decide(f, LocalDate.parse("2026-09-01"), packs)
        assertTrue(on0901.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", on0901.reasonCode)
        assertEquals(320000L, on0901.appliedThresholdFen)
    }

    @Test
    fun `local clause effective the same day as national rule cannot narrow vision notice coverage`() {
        // The narrow clause is effective 2026-01-01, same day as national. Vision must still win.
        val f = facts("RIVER_CITY", CaseType.CRIMINAL_NOTICE, DisabilityKind.VISION, true, 600000)
        val out = engine.decide(f, LocalDate.parse("2026-01-01"), allPacks)
        assertTrue(out.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", out.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", out.decisiveRuleId)
    }
}
