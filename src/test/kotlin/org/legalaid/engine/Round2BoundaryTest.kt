package org.legalaid.engine

import org.legalaid.domain.ApplicantFacts
import org.legalaid.domain.DecisionResult
import org.legalaid.domain.ReasonCode
import org.legalaid.newTestEnv
import org.legalaid.policy.Seed
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Round2BoundaryTest {

    private lateinit var env: org.legalaid.TestEnv

    @BeforeTest
    fun setUp() { env = newTestEnv() }

    @AfterTest
    fun tearDown() = env.close()

    private fun civilFacts(income: Long?, cert: String? = null, appId: String = "R2") =
        ApplicantFacts(
            applicationId = appId,
            jurisdiction = Seed.JURISDICTION_RIVER,
            disabilityKind = "MOBILITY",
            hasDisability = true,
            fixedIncome = true,
            monthlyIncomeFen = income,
            caseType = "CIVIL",
            lowIncomeCertificate = cert
        )

    @Test
    fun `2026-08-31 uses v1 threshold 280000 and v2 certificate path is inactive`() {
        val outcome = env.engine.decide(civilFacts(300000L, cert = "LOW_INCOME_A"), "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, outcome.result)
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, outcome.reasonCode)
        assertTrue(outcome.policyVersions.none { it.policyPackId == "LOC-RIVER-2026-02" })
        val certRule = outcome.trace.none { it.ruleId == "LOC-RIVER-CERT-02" }
        assertTrue(certRule, "Certificate rule must not be evaluated before 2026-09-01")
    }

    @Test
    fun `2026-09-01 uses v2 threshold 320000 and certificate path is active`() {
        val outcome = env.engine.decide(civilFacts(300000L, cert = "LOW_INCOME_A"), "2026-09-01")
        assertEquals(DecisionResult.ELIGIBLE, outcome.result)
        assertTrue(outcome.policyVersions.any { it.policyPackId == "LOC-RIVER-2026-02" && it.precedence == 210 })
        val thresholdEntry = outcome.trace.first { it.ruleId == "LOC-RIVER-THRESHOLD-02" }
        assertEquals("320000", thresholdEntry.parameterValues["thresholdFen"])
        val certEntry = outcome.trace.first { it.ruleId == "LOC-RIVER-CERT-02" }
        assertTrue(certEntry.matched)
    }

    @Test
    fun `threshold boundary - exactly 320000 is eligible on 2026-09-01`() {
        val outcome = env.engine.decide(civilFacts(320000L), "2026-09-01")
        assertEquals(DecisionResult.ELIGIBLE, outcome.result)
        assertEquals(ReasonCode.INCOME_WITHIN_THRESHOLD, outcome.reasonCode)
    }

    @Test
    fun `threshold boundary - 320001 is ineligible on 2026-09-01`() {
        val outcome = env.engine.decide(civilFacts(320001L), "2026-09-01")
        assertEquals(DecisionResult.INELIGIBLE, outcome.result)
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, outcome.reasonCode)
    }

    @Test
    fun `threshold boundary - exactly 280000 is eligible on 2026-08-31`() {
        val outcome = env.engine.decide(civilFacts(280000L), "2026-08-31")
        assertEquals(DecisionResult.ELIGIBLE, outcome.result)
        assertEquals(ReasonCode.INCOME_WITHIN_THRESHOLD, outcome.reasonCode)
    }

    @Test
    fun `certificate grants eligibility despite high income only on or after 2026-09-01`() {
        val before = env.engine.decide(civilFacts(9_000_000L, cert = "LOW_INCOME_A", appId = "R2B"), "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, before.result)

        val after = env.engine.decide(civilFacts(9_000_000L, cert = "LOW_INCOME_A", appId = "R2A"), "2026-09-01")
        assertEquals(DecisionResult.ELIGIBLE, after.result)
        assertEquals(ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE, after.reasonCode)
    }

    @Test
    fun `both v1 and v2 packs are active on 2026-09-01 but higher precedence v2 threshold wins`() {
        val outcome = env.engine.decide(civilFacts(300000L), "2026-09-01")
        val v1 = outcome.policyVersions.first { it.policyPackId == "LOC-RIVER-2026-01" }
        val v2 = outcome.policyVersions.first { it.policyPackId == "LOC-RIVER-2026-02" }
        assertEquals(200, v1.precedence)
        assertEquals(210, v2.precedence)
        val winner = outcome.trace
            .filter { it.ruleType == org.legalaid.domain.RuleType.INCOME_THRESHOLD && it.matched }
            .maxBy { it.precedence }
        assertEquals("LOC-RIVER-THRESHOLD-02", winner.ruleId)
    }
}
