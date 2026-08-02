package org.legalaid.engine

import org.legalaid.domain.ApplicantFacts
import org.legalaid.domain.DecisionResult
import org.legalaid.domain.ReasonCode
import org.legalaid.newTestEnv
import org.legalaid.policy.Seed
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReviewFixtureTest {

    private val env = newTestEnv()

    @AfterTest
    fun tearDown() = env.close()

    private fun facts(
        appId: String,
        disability: String? = null,
        hasDisability: Boolean = disability != null,
        fixedIncome: Boolean? = null,
        income: Long? = null,
        caseType: String = "CIVIL",
        cert: String? = null
    ) = ApplicantFacts(
        applicationId = appId,
        jurisdiction = Seed.JURISDICTION_RIVER,
        disabilityKind = disability,
        hasDisability = hasDisability,
        fixedIncome = fixedIncome,
        monthlyIncomeFen = income,
        caseType = caseType,
        lowIncomeCertificate = cert
    )

    @Test
    fun `APP-101 hearing disability criminal notice national coverage wins despite high income`() {
        val f = facts(
            appId = "APP-101",
            disability = "HEARING",
            fixedIncome = true,
            income = 600000L,
            caseType = "CRIMINAL_NOTICE"
        )
        val outcome = env.engine.decide(f, "2026-06-15")

        assertEquals(DecisionResult.ELIGIBLE, outcome.result)
        assertEquals(ReasonCode.CRIMINAL_NOTICE_COVERED, outcome.reasonCode)

        val criminalEntry = outcome.trace.first { it.ruleId == "NAT-CRIMINAL-NOTICE" }
        assertTrue(criminalEntry.matched)
        assertEquals("NAT-2026-01", criminalEntry.policyPackId)
        assertTrue(criminalEntry.factFields.containsAll(listOf("disabilityKind", "caseType")))

        val incomeEntry = outcome.trace.first { it.ruleId == "NAT-INCOME" }
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, incomeEntry.reasonCode)

        val nationalGrants = outcome.trace.count {
            it.matched && it.reasonCode in listOf(
                ReasonCode.CRIMINAL_NOTICE_COVERED,
                ReasonCode.ECON_CHECK_WAIVED_NO_FIXED_INCOME,
                ReasonCode.INCOME_WITHIN_THRESHOLD
            )
        }
        assertTrue(nationalGrants >= 1, "At least one national rule must grant eligibility")
    }

    @Test
    fun `APP-102 mobility disability no fixed income civil case waives economic verification`() {
        val f = facts(
            appId = "APP-102",
            disability = "MOBILITY",
            fixedIncome = false,
            income = 999999L,
            caseType = "CIVIL"
        )
        val outcome = env.engine.decide(f, "2026-06-15")

        assertEquals(DecisionResult.ELIGIBLE, outcome.result)
        assertEquals(ReasonCode.ECON_CHECK_WAIVED_NO_FIXED_INCOME, outcome.reasonCode)

        val waiver = outcome.trace.first { it.ruleId == "NAT-NO-INCOME" }
        assertTrue(waiver.matched)
        assertTrue(waiver.factFields.containsAll(listOf("hasDisability", "fixedIncome")))

        val incomeEntry = outcome.trace.first { it.ruleId == "NAT-INCOME" }
        assertEquals("SKIPPED", incomeEntry.conclusion)
        assertTrue(incomeEntry.explanation.contains("waived", ignoreCase = true))
    }

    @Test
    fun `APP-103 income below local threshold before Sep is ineligible then eligible on Sep 1`() {
        val f = facts(
            appId = "APP-103",
            disability = "MOBILITY",
            fixedIncome = true,
            income = 300000L,
            caseType = "CIVIL"
        )

        val before = env.engine.decide(f, "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, before.result)
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, before.reasonCode)
        val beforeLocalThreshold = before.trace
            .first { it.ruleId == "LOC-RIVER-THRESHOLD-01" }
        assertEquals("280000", beforeLocalThreshold.parameterValues["thresholdFen"])

        val after = env.engine.decide(f, "2026-09-01")
        assertEquals(DecisionResult.ELIGIBLE, after.result)
        assertEquals(ReasonCode.INCOME_WITHIN_THRESHOLD, after.reasonCode)
        val afterLocalThreshold = after.trace
            .first { it.ruleId == "LOC-RIVER-THRESHOLD-02" }
        assertEquals("320000", afterLocalThreshold.parameterValues["thresholdFen"])
    }

    @Test
    fun `trace entries carry policy id version and precedence for every step`() {
        val f = facts("APP-TRACE", disability = "VISION", fixedIncome = true, income = 100L, caseType = "CRIMINAL_NOTICE")
        val outcome = env.engine.decide(f, "2026-09-01")
        outcome.trace.forEach { entry ->
            assertNotNull(entry.policyPackId)
            assertTrue(entry.policyPackVersion >= 1)
            assertTrue(entry.precedence > 0)
            assertNotNull(entry.scope)
        }
        val v2 = outcome.policyVersions.first { it.policyPackId == "LOC-RIVER-2026-02" }
        assertEquals(210, v2.precedence)
        assertNotNull(v2.contentHash)
    }
}
