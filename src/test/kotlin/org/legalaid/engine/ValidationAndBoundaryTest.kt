package org.legalaid.engine

import org.legalaid.domain.ApplicantFacts
import org.legalaid.newTestEnv
import org.legalaid.policy.Seed
import org.legalaid.validation.FactValidator
import org.legalaid.validation.ValidationError
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ValidationAndBoundaryTest {

    private val env = newTestEnv()

    @AfterTest
    fun tearDown() = env.close()

    private fun baseFacts(
        disability: String? = "MOBILITY",
        fixedIncome: Boolean? = true,
        income: Long? = 1000L,
        caseType: String = "CIVIL"
    ) = ApplicantFacts(
        applicationId = "APP-V",
        jurisdiction = Seed.JURISDICTION_RIVER,
        disabilityKind = disability,
        hasDisability = disability != null,
        fixedIncome = fixedIncome,
        monthlyIncomeFen = income,
        caseType = caseType
    )

    @Test
    fun `unknown disability kind is a validation error`() {
        val errors = FactValidator.validate(baseFacts(disability = "WINGED"), "2026-06-01")
        assertTrue(errors.any { it is ValidationError.UnknownDisabilityKind })
    }

    @Test
    fun `malformed date is a validation error`() {
        val errors = FactValidator.validate(baseFacts(), "06/2026")
        assertTrue(errors.any { it is ValidationError.MalformedDate })
    }

    @Test
    fun `negative income is a validation error`() {
        val errors = FactValidator.validate(baseFacts(income = -500L), "2026-06-01")
        assertTrue(errors.any { it is ValidationError.NegativeIncome })
    }

    @Test
    fun `unknown case type is a validation error`() {
        val errors = FactValidator.validate(baseFacts(caseType = "MILITARY"), "2026-06-01")
        assertTrue(errors.any { it is ValidationError.UnknownCaseType })
    }

    @Test
    fun `service rejects invalid facts`() {
        val ex = assertFailsWith<org.legalaid.validation.ValidationException> {
            env.service.decide(baseFacts(disability = "WINGED"), "2026-06-01")
        }
        assertTrue(ex.errors.any { it is ValidationError.UnknownDisabilityKind })
    }

    @Test
    fun `half-open interval - national pack active exactly on effectiveFrom`() {
        val f = baseFacts(income = 5000L)
        val outcome = env.engine.decide(f, "2026-01-01")
        assertTrue(outcome.policyVersions.any { it.policyPackId == "NAT-2026-01" })
        assertEquals(org.legalaid.domain.DecisionResult.ELIGIBLE, outcome.result)
    }

    @Test
    fun `half-open interval - day before national effective is a policy gap`() {
        val f = baseFacts(income = 5000L)
        assertFailsWith<NoApplicablePolicyException> {
            env.engine.decide(f, "2025-12-31")
        }
    }

    @Test
    fun `half-open interval - local pack active exactly on effectiveFrom March 1`() {
        val f = baseFacts(income = 250000L)
        val outcome = env.engine.decide(f, "2026-03-01")
        val localActive = outcome.policyVersions.any {
            it.policyPackId == "LOC-RIVER-2026-01" && it.precedence == 200
        }
        assertTrue(localActive, "Local pack v1 must be active on 2026-03-01")
    }

    @Test
    fun `half-open interval - day before local effective uses national threshold only`() {
        val f = baseFacts(income = 250000L)
        val outcome = env.engine.decide(f, "2026-02-28")
        val localActive = outcome.policyVersions.any { it.scope == org.legalaid.domain.PolicyScope.LOCAL }
        assertEquals(false, localActive, "No local pack before 2026-03-01")
        assertEquals(org.legalaid.domain.DecisionResult.INELIGIBLE, outcome.result)
    }

    @Test
    fun `overlapping local packs - higher precedence v2 threshold wins on Sep 1`() {
        val f = baseFacts(income = 300000L)
        val outcome = env.engine.decide(f, "2026-09-01")
        val v1 = outcome.policyVersions.first { it.policyPackId == "LOC-RIVER-2026-01" }
        val v2 = outcome.policyVersions.first { it.policyPackId == "LOC-RIVER-2026-02" }
        assertEquals(200, v1.precedence)
        assertEquals(210, v2.precedence)
        assertEquals(org.legalaid.domain.DecisionResult.ELIGIBLE, outcome.result)
    }

    @Test
    fun `low income certificate grants eligibility under local v2`() {
        val f = baseFacts(income = 900000L, caseType = "CIVIL").copy(
            lowIncomeCertificate = "LOW_INCOME_A"
        )
        val outcome = env.engine.decide(f, "2026-09-01")
        assertEquals(org.legalaid.domain.DecisionResult.ELIGIBLE, outcome.result)
        assertEquals(org.legalaid.domain.ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE, outcome.reasonCode)
    }

    @Test
    fun `low income certificate not available before v2 effective date`() {
        val f = baseFacts(income = 900000L).copy(lowIncomeCertificate = "LOW_INCOME_A")
        val outcome = env.engine.decide(f, "2026-08-31")
        assertEquals(org.legalaid.domain.DecisionResult.INELIGIBLE, outcome.result)
    }

    @Test
    fun `vision and speech disabilities also covered for criminal notice`() {
        listOf("VISION", "SPEECH").forEach { kind ->
            val f = baseFacts(disability = kind, fixedIncome = true, income = 900000L, caseType = "CRIMINAL_NOTICE")
            val outcome = env.engine.decide(f, "2026-06-01")
            assertEquals(org.legalaid.domain.DecisionResult.ELIGIBLE, outcome.result, "kind=$kind")
            assertEquals(org.legalaid.domain.ReasonCode.CRIMINAL_NOTICE_COVERED, outcome.reasonCode)
        }
    }

    @Test
    fun `mobility disability is not covered by criminal notice rule`() {
        val f = baseFacts(disability = "MOBILITY", fixedIncome = true, income = 900000L, caseType = "CRIMINAL_NOTICE")
        val outcome = env.engine.decide(f, "2026-06-01")
        assertEquals(org.legalaid.domain.DecisionResult.INELIGIBLE, outcome.result)
    }

    @Test
    fun `unknown certificate is a validation error`() {
        val errors = FactValidator.validate(
            baseFacts().copy(lowIncomeCertificate = "FAKE_CERT"),
            "2026-06-01"
        )
        assertTrue(errors.any { it is ValidationError.UnknownCertificate })
    }
}
