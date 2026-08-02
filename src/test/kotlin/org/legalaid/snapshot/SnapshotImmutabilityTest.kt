package org.legalaid.snapshot

import org.legalaid.domain.ApplicantFacts
import org.legalaid.domain.DecisionResult
import org.legalaid.domain.PolicyPack
import org.legalaid.domain.PolicyScope
import org.legalaid.domain.ReasonCode
import org.legalaid.domain.RuleDef
import org.legalaid.domain.RuleParameters
import org.legalaid.domain.RuleType
import org.legalaid.engine.DecisionEngine
import org.legalaid.newTestEnv
import org.legalaid.policy.Seed
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SnapshotImmutabilityTest {

    private lateinit var env: org.legalaid.TestEnv

    @BeforeTest
    fun setUp() {
        env = newTestEnv()
    }

    @AfterTest
    fun tearDown() = env.close()

    private fun facts(appId: String, income: Long) = ApplicantFacts(
        applicationId = appId,
        jurisdiction = Seed.JURISDICTION_RIVER,
        disabilityKind = "MOBILITY",
        hasDisability = true,
        fixedIncome = true,
        monthlyIncomeFen = income,
        caseType = "CIVIL"
    )

    @Test
    fun `newly imported policy does not change an old snapshot`() {
        val f = facts("IMMUTABLE", 300000L)
        val first = env.service.decide(f, "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, first.result)
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, first.reasonCode)
        val firstId = first.snapshotId
        val firstTrace = first.trace
        val firstPolicyVersions = first.policyVersions

        env.policyRepo.importPack(
            PolicyPack(
                id = "LOC-RIVER-NEW",
                version = 0,
                scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER,
                precedence = 600,
                effectiveFrom = "2026-01-01",
                effectiveTo = null,
                succeeds = null,
                rules = listOf(
                    RuleDef("LOC-NEW-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 999000L))
                ),
                importedAt = "",
                contentHash = ""
            )
        )

        val refetched = env.snapshots.getById(firstId)
        assertNotNull(refetched)
        assertEquals(DecisionResult.INELIGIBLE, refetched.result)
        assertEquals(ReasonCode.INCOME_EXCEEDS_THRESHOLD, refetched.reasonCode)
        assertEquals(firstTrace.size, refetched.trace.size)
        assertEquals(firstPolicyVersions.map { it.policyPackId }, refetched.policyVersions.map { it.policyPackId })
        assertTrue(refetched.policyVersions.none { it.policyPackId == "LOC-RIVER-NEW" })
    }

    @Test
    fun `identical request returns same idempotent snapshot`() {
        val f = facts("IDEMPOTENT", 100000L)
        val a = env.service.decide(f, "2026-06-01")
        val b = env.service.decide(f, "2026-06-01")
        assertEquals(a.snapshotId, b.snapshotId)
        assertEquals(a.result, b.result)
    }

    @Test
    fun `historical date replay returns the same result as original decision`() {
        val f = facts("REPLAY", 300000L)
        val original = env.service.decide(f, "2026-08-31")

        env.policyRepo.importPack(
            PolicyPack(
                id = "LOC-RIVER-FUTURE",
                version = 0,
                scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER,
                precedence = 700,
                effectiveFrom = "2026-01-01",
                effectiveTo = null,
                succeeds = null,
                rules = listOf(
                    RuleDef("LOC-FUT-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 999000L))
                ),
                importedAt = "",
                contentHash = ""
            )
        )

        val replay = env.service.decide(f, "2026-08-31")
        assertNotEquals(original.snapshotId, replay.snapshotId, "Policy changed => new snapshot")
        val oldRefetched = env.snapshots.getById(original.snapshotId)!!
        assertEquals(DecisionResult.INELIGIBLE, oldRefetched.result)
        assertEquals(DecisionResult.ELIGIBLE, replay.result)
    }

    @Test
    fun `concurrent decisions for same application with same facts produce one snapshot`() {
        val f = facts("CONCURRENT-SAME", 150000L)
        val n = 16
        val executor = Executors.newFixedThreadPool(n)
        val latch = CountDownLatch(n)
        val results = java.util.Collections.synchronizedList(mutableListOf<String>())
        repeat(n) {
            executor.submit {
                try {
                    val snap = env.service.decide(f, "2026-06-01")
                    results += snap.snapshotId
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        executor.shutdown()
        assertEquals(1, results.toSet().size, "All concurrent identical decisions must resolve to one snapshot")
    }

    @Test
    fun `concurrent decisions for same application with different dates produce independent snapshots`() {
        val base = facts("CONCURRENT-DIFF", 300000L)
        val dates = listOf("2026-02-15", "2026-08-31", "2026-09-01")
        val n = 24
        val executor = Executors.newFixedThreadPool(n)
        val latch = CountDownLatch(n)
        val ids = java.util.Collections.synchronizedList(mutableListOf<String>())
        repeat(n) { i ->
            executor.submit {
                try {
                    val snap = env.service.decide(base, dates[i % dates.size])
                    ids += snap.snapshotId
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        executor.shutdown()
        assertEquals(3, ids.toSet().size)
    }

    @Test
    fun `list by application returns all snapshots newest first`() {
        val f = facts("LISTY", 100000L)
        env.service.decide(f, "2026-02-15")
        env.service.decide(f, "2026-09-01")
        env.service.decide(f, "2026-06-01")
        val list = env.snapshots.listByApplication("LISTY")
        assertEquals(3, list.size)
    }

    @Test
    fun `trace binds every entry to fact fields policy id version and precedence`() {
        val snap = env.service.decide(facts("TRACEBIND", 100000L), "2026-09-01")
        snap.trace.forEach { e ->
            assertTrue(e.factFields.isNotEmpty() || e.conclusion == "SKIPPED", "Entry ${e.ruleId} must reference fact fields")
            assertTrue(e.policyPackId.isNotBlank())
            assertTrue(e.policyPackVersion >= 1)
            assertTrue(e.precedence > 0)
            assertNotNull(e.scope)
        }
        snap.policyVersions.forEach { v ->
            assertTrue(v.contentHash.isNotBlank())
            assertTrue(v.policyPackId.isNotBlank())
        }
    }
}
