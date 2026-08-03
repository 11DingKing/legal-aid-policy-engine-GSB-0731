package org.legalaid.review

import org.legalaid.domain.*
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

class ReviewServiceTest {

    private lateinit var env: org.legalaid.TestEnv

    @BeforeTest
    fun setUp() { env = newTestEnv() }

    @AfterTest
    fun tearDown() = env.close()

    private fun app103Facts(income: Long = 300000L) = ApplicantFacts(
        applicationId = "APP-103",
        jurisdiction = Seed.JURISDICTION_RIVER,
        disabilityKind = "MOBILITY",
        hasDisability = true,
        fixedIncome = true,
        monthlyIncomeFen = income,
        caseType = "CIVIL"
    )

    @Test
    fun `fact correction review produces field diffs and flips ineligible to eligible`() {
        val original = env.service.decide(app103Facts(300000L), "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, original.result)

        val corrected = app103Facts(250000L)
        val review = env.reviewService.review(
            ReviewRequest(
                originalSnapshotId = original.snapshotId,
                reviewDate = "2026-08-31",
                correctedFacts = corrected
            )
        )

        assertEquals(DecisionResult.ELIGIBLE, review.reviewResult)
        assertEquals(ReasonCode.INCOME_WITHIN_THRESHOLD, review.reviewReasonCode)
        assertTrue(review.factCorrected)
        assertEquals(false, review.policyBackfilled)

        val incomeDiff = review.fieldDiffs.first { it.field == "monthlyIncomeFen" }
        assertTrue(incomeDiff.changed)
        assertEquals("300000", incomeDiff.before)
        assertEquals("250000", incomeDiff.after)

        val unchanged = review.fieldDiffs.filter { !it.changed }
        assertTrue(unchanged.any { it.field == "caseType" })

        val reasonChange = review.reasonCodeChanges.first { it.reasonCode == ReasonCode.INCOME_EXCEEDS_THRESHOLD }
        assertEquals(ChangeType.FAILED, reasonChange.change)

        val originalAfter = env.snapshots.getById(original.snapshotId)!!
        assertEquals(DecisionResult.INELIGIBLE, originalAfter.result, "Original snapshot must not be rewritten")
    }

    @Test
    fun `policy backfill review uses new policy while facts unchanged`() {
        val original = env.service.decide(app103Facts(300000L), "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, original.result)

        env.policyRepo.importPack(
            PolicyPack(
                id = "LOC-RIVER-BACKFILL",
                version = 0,
                scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER,
                precedence = 250,
                effectiveFrom = "2026-08-01",
                effectiveTo = null,
                succeeds = null,
                rules = listOf(
                    RuleDef("BACKFILL-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 350000L))
                ),
                importedAt = "",
                contentHash = ""
            )
        )

        val review = env.reviewService.review(
            ReviewRequest(
                originalSnapshotId = original.snapshotId,
                reviewDate = "2026-08-31"
            )
        )

        assertEquals(DecisionResult.ELIGIBLE, review.reviewResult)
        assertEquals(ReasonCode.INCOME_WITHIN_THRESHOLD, review.reviewReasonCode)
        assertEquals(false, review.factCorrected)
        assertTrue(review.policyBackfilled)
        assertTrue(review.fieldDiffs.none { it.changed }, "No facts changed in a pure policy backfill")
        assertTrue(review.reviewPolicyVersions.any { it.policyPackId == "LOC-RIVER-BACKFILL" })
        assertTrue(review.replayChain.isNotEmpty(), "Replay chain must be present")
    }

    @Test
    fun `APP-103 concurrent fact correction and policy backfill produce coexisting reviews without merging`() {
        val original = env.service.decide(app103Facts(300000L), "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, original.result)

        env.policyRepo.importPack(
            PolicyPack(
                id = "LOC-RIVER-BACKFILL",
                version = 0,
                scope = PolicyScope.LOCAL,
                jurisdiction = Seed.JURISDICTION_RIVER,
                precedence = 250,
                effectiveFrom = "2026-08-01",
                effectiveTo = null,
                succeeds = null,
                rules = listOf(
                    RuleDef("BACKFILL-TH", RuleType.INCOME_THRESHOLD, RuleParameters(thresholdFen = 350000L))
                ),
                importedAt = "",
                contentHash = ""
            )
        )

        val backfillPolicyVersion = env.policyRepo.allPacks()
            .first { it.id == "LOC-RIVER-BACKFILL" }
            .let { PolicyVersionPin(it.id, it.version) }
        val originalPolicyPins = original.policyVersions.map { PolicyVersionPin(it.policyPackId, it.version) }

        val n = 2
        val executor = Executors.newFixedThreadPool(n)
        val start = CountDownLatch(1)
        val done = CountDownLatch(n)
        val results = java.util.Collections.synchronizedList(mutableListOf<ReviewResult>())
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())

        executor.submit {
            try {
                start.await()
                val r = env.reviewService.review(
                    ReviewRequest(
                        originalSnapshotId = original.snapshotId,
                        reviewDate = "2026-08-31",
                        correctedFacts = app103Facts(250000L),
                        pinnedPolicyVersions = originalPolicyPins
                    )
                )
                results += r
            } catch (e: Throwable) { synchronized(errors) { errors += e } } finally { done.countDown() }
        }
        executor.submit {
            try {
                start.await()
                val r = env.reviewService.review(
                    ReviewRequest(
                        originalSnapshotId = original.snapshotId,
                        reviewDate = "2026-08-31",
                        correctedFacts = null,
                        pinnedPolicyVersions = originalPolicyPins + backfillPolicyVersion
                    )
                )
                results += r
            } catch (e: Throwable) { synchronized(errors) { errors += e } } finally { done.countDown() }
        }
        start.countDown()
        done.await()
        executor.shutdown()

        assertTrue(errors.isEmpty(), "Unexpected errors: ${errors.map { it.message }}")
        assertEquals(2, results.size, "Both reviews must coexist")

        val factReview = results.first { it.factCorrected }
        val policyReview = results.first { it.policyBackfilled }

        assertNotEquals(factReview.reviewId, policyReview.reviewId, "Reviews must have distinct IDs")
        assertNotEquals(factReview.factVersionHash, policyReview.factVersionHash)
        assertNotEquals(factReview.policyVersionHash, policyReview.policyVersionHash)

        assertTrue(factReview.factCorrected)
        assertEquals(false, factReview.policyBackfilled)
        assertEquals(DecisionResult.ELIGIBLE, factReview.reviewResult)
        assertTrue(factReview.fieldDiffs.first { it.field == "monthlyIncomeFen" }.changed)

        assertTrue(policyReview.policyBackfilled)
        assertEquals(false, policyReview.factCorrected)
        assertEquals(DecisionResult.ELIGIBLE, policyReview.reviewResult)
        assertTrue(policyReview.fieldDiffs.none { it.changed })

        val originalAfter = env.snapshots.getById(original.snapshotId)!!
        assertEquals(DecisionResult.INELIGIBLE, originalAfter.result)
    }

    @Test
    fun `review replay chain references policy id version and precedence for every step`() {
        val original = env.service.decide(app103Facts(300000L), "2026-09-01")
        val review = env.reviewService.review(
            ReviewRequest(original.snapshotId, "2026-09-01")
        )
        review.replayChain.forEach { step ->
            assertTrue(step.policyPackId.isNotBlank())
            assertTrue(step.policyPackVersion >= 1)
            assertTrue(step.precedence > 0)
            assertNotNull(step.scope)
        }
    }

    @Test
    fun `review with nonexistent original snapshot throws 404-mapped exception`() {
        val ex = kotlin.test.assertFailsWith<OriginalSnapshotNotFoundException> {
            env.reviewService.review(
                ReviewRequest("SNAP-DOESNOTEXIST", "2026-09-01")
            )
        }
        assertTrue(ex.message!!.contains("SNAP-DOESNOTEXIST"))
    }

    @Test
    fun `identical review requests are idempotent and return same review id`() {
        val original = env.service.decide(app103Facts(300000L), "2026-08-31")
        val corrected = app103Facts(250000L)
        val req = ReviewRequest(original.snapshotId, "2026-08-31", correctedFacts = corrected)
        val a = env.reviewService.review(req)
        val b = env.reviewService.review(req)
        assertEquals(a.reviewId, b.reviewId)
        assertEquals(a.factVersionHash, b.factVersionHash)
        assertEquals(a.policyVersionHash, b.policyVersionHash)
    }

    @Test
    fun `historical date replay - reviewing on Sep 1 with v2 policies uses threshold 320000`() {
        val original = env.service.decide(app103Facts(300000L), "2026-08-31")
        assertEquals(DecisionResult.INELIGIBLE, original.result)

        val replay = env.reviewService.review(
            ReviewRequest(original.snapshotId, "2026-09-01")
        )
        assertEquals(DecisionResult.ELIGIBLE, replay.reviewResult)
        assertEquals(ReasonCode.INCOME_WITHIN_THRESHOLD, replay.reviewReasonCode)
        assertTrue(replay.policyBackfilled, "Policy set changed between v1 and v2 dates")
        val thresholdStep = replay.replayChain.first { it.conclusion == "ELIGIBLE" && it.reasonCode == ReasonCode.INCOME_WITHIN_THRESHOLD }
        assertTrue(thresholdStep.policyPackId == "LOC-RIVER-2026-02")
    }

    @Test
    fun `snapshot hash is deterministic for same facts and policies`() {
        val facts = app103Facts(250000L)
        val h1 = ReviewStore.factHash(facts, "2026-08-31")
        val h2 = ReviewStore.factHash(facts, "2026-08-31")
        assertEquals(h1, h2)
        val h3 = ReviewStore.factHash(app103Facts(260000L), "2026-08-31")
        assertNotEquals(h1, h3)
    }

    @Test
    fun `policy hash is deterministic and order-independent`() {
        val versions = listOf(
            PolicyVersionRef("NAT", 1, 100, PolicyScope.NATIONAL, "abc"),
            PolicyVersionRef("LOC", 1, 200, PolicyScope.LOCAL, "def")
        )
        val h1 = ReviewStore.policyHash(versions)
        val h2 = ReviewStore.policyHash(versions.reversed())
        assertEquals(h1, h2, "Policy hash must be order-independent")
        val h3 = ReviewStore.policyHash(
            versions + PolicyVersionRef("LOC2", 1, 300, PolicyScope.LOCAL, "ghi")
        )
        assertNotEquals(h1, h3)
    }

    @Test
    fun `review trace ordering is deterministic across repeated calls`() {
        val original = env.service.decide(app103Facts(300000L), "2026-09-01")
        val r1 = env.reviewService.review(ReviewRequest(original.snapshotId, "2026-09-01"))
        val r2 = env.reviewService.review(ReviewRequest(original.snapshotId, "2026-09-01"))
        val ids1 = r1.replayChain.map { it.ruleId }
        val ids2 = r2.replayChain.map { it.ruleId }
        assertEquals(ids1, ids2, "Trace rule order must be deterministic")
        val steps1 = r1.replayChain.map { it.step }
        assertEquals((1..steps1.size).toList(), steps1, "Steps must be sequentially numbered")
    }

    @Test
    fun `review reason code changes show newly granted for certificate path`() {
        val original = env.service.decide(
            app103Facts(900000L).copy(lowIncomeCertificate = "LOW_INCOME_A"),
            "2026-08-31"
        )
        assertEquals(DecisionResult.INELIGIBLE, original.result)

        val review = env.reviewService.review(
            ReviewRequest(original.snapshotId, "2026-09-01")
        )
        assertEquals(DecisionResult.ELIGIBLE, review.reviewResult)
        assertEquals(ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE, review.reviewReasonCode)

        val certChange = review.reasonCodeChanges
            .firstOrNull { it.reasonCode == ReasonCode.LOCAL_LOW_INCOME_CERTIFICATE }
        assertNotNull(certChange)
        assertEquals(ChangeType.NEWLY_GRANTED, certChange.change)
    }

    @Test
    fun `list reviews by application returns all reviews`() {
        val original = env.service.decide(app103Facts(300000L), "2026-08-31")
        env.reviewService.review(
            ReviewRequest(original.snapshotId, "2026-08-31", correctedFacts = app103Facts(250000L))
        )
        env.reviewService.review(
            ReviewRequest(original.snapshotId, "2026-09-01")
        )
        val list = env.reviewStore.listByApplication("APP-103")
        assertEquals(2, list.size)
    }
}
