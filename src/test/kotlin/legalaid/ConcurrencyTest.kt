package legalaid

import legalaid.api.DecisionRequest
import legalaid.api.FactsOverride
import legalaid.api.PolicyPackImport
import legalaid.api.ReviewRequest
import legalaid.api.RuleImport
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.ImportResult
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.model.PolicyPack
import legalaid.seed.SeedData
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ConcurrencyTest {
    lateinit var dir: File

    @AfterTest
    fun cleanup() {
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private fun services(): Triple<DecisionService, ReviewService, Pair<PolicyRepository, Pair<DecisionRepository, ReviewRepository>>> {
        dir = Files.createTempDirectory("legalaid-conc").toFile()
        val db = Database("jdbc:sqlite:${File(dir, "test.db").absolutePath}")
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine { policies.contentHash(it) }
        SeedData.BASELINE.forEach { policies.insert(it) }
        return Triple(
            DecisionService(policies, decisions, engine),
            ReviewService(policies, decisions, reviews, engine),
            policies to (decisions to reviews),
        )
    }

    private fun <T> runConcurrently(count: Int, block: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(minOf(count, 16))
        val start = CountDownLatch(1)
        val results = ConcurrentHashMap<Int, T>()
        val futures = (0 until count).map { i ->
            pool.submit {
                start.await()
                results[i] = block(i)
            }
        }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        return (0 until count).map { results[it]!! }
    }

    @Test
    fun `concurrent identical decisions collapse to one immutable snapshot`() {
        val (decisionService, _, repos) = services()
        val decisions = repos.second.first
        val req = DecisionRequest("APP", "RIVER_CITY", "CIVIL", null, true, 270000, emptyList(), "2026-03-01")
        val results = runConcurrently(24) { decisionService.decide(req) }
        val ids = results.map { it.decisionId }.toSet()
        assertEquals(1, ids.size, "all identical decisions must collapse to a single snapshot id")
        assertEquals(1, decisions.count())
    }

    @Test
    fun `concurrent imports of the same pack - exactly one content hash becomes effective`() {
        val (_, _, repos) = services()
        val policies = repos.first
        // Same pack_id submitted concurrently: some threads submit byte-identical content, others
        // submit diverging content. Exactly one content hash may become effective.
        val base = PolicyPackImport(
            packId = "RACE", level = "LOCAL", jurisdiction = "RIVER_CITY", effectiveFrom = "2026-01-01",
            effectiveTo = null, precedence = 400, supersedes = null,
            rules = listOf(RuleImport("R", 1, "INCOME_THRESHOLD", emptyList(), 300000, emptyList(),
                "INCOME_WITHIN_THRESHOLD", "INCOME_EXCEEDS_THRESHOLD")),
        )
        val variants = (0 until 24).map { i ->
            // Two content groups, each submitted by many threads: group A is the base content,
            // group B diverges by precedence. Whichever group wins the create, its other copies
            // become no-ops and every copy of the losing group is rejected as a conflict.
            val body = if (i % 2 == 0) base else base.copy(precedence = 401)
            legalaid.api.PolicyPackValidator.validate(body)
        }
        // There must be both identical and diverging submissions in the mix.
        val distinctHashes = variants.map { policies.contentHash(it) }.toSet()
        assertEquals(2, distinctHashes.size, "test must mix two distinct contents for one pack_id")

        val outcomes = runConcurrently(variants.size) { i ->
            runCatching { policies.insert(variants[i]) }
        }
        val successes = outcomes.mapNotNull { it.getOrNull() }
        val created = successes.filterIsInstance<ImportResult.Created>()
        val unchanged = successes.filterIsInstance<ImportResult.Unchanged>()
        val conflicts = outcomes.mapNotNull { it.exceptionOrNull() }

        // Exactly one create wins the pack_id; there is exactly one stored row / effective hash.
        assertEquals(1, created.size, "exactly one import may create the pack_id")
        val stored = policies.find("RACE")!!
        val effectiveHash = stored.second
        assertEquals(created.single().contentHash, effectiveHash)
        assertEquals(1, policies.list().count { it.pack.packId == "RACE" })
        // Every non-conflicting import agrees on the single effective content hash...
        successes.forEach { assertEquals(effectiveHash, it.contentHash) }
        // Submissions matching the winner become no-ops; the rest are rejected as conflicts.
        assertTrue(unchanged.isNotEmpty(), "identical submissions after the winner must be no-ops")
        assertTrue(conflicts.isNotEmpty(), "diverging submissions must be rejected as conflicts")
        conflicts.forEach { assertTrue(it is legalaid.api.ApiException && (it as legalaid.api.ApiException).code == "PACK_CONFLICT") }
        // ...and every attempt is accounted for as created, unchanged, or a rejected conflict.
        assertEquals(variants.size, created.size + unchanged.size + conflicts.size)
    }

    @Test
    fun `concurrent fact-correction and policy-backfill reviews coexist without merging`() {
        val (decisionService, reviewService, repos) = services()
        val policies = repos.first
        val reviews = repos.second.second
        val original = decisionService.decide(
            DecisionRequest("APP-103", "RIVER_CITY", "CIVIL", "MOBILITY", true, 300000, emptyList(), "2026-08-31"))
        assertFalse(original.eligible) // 300000 exceeds baseline 280000 threshold on 08-31
        policies.insert(SeedData.LOCAL_RIVER_2026_02)

        // Two genuinely different reviews of the same original decision, run concurrently:
        //  - fact correction: income -> 250000, PINNED to the ORIGINAL policy set (no round-2 pack);
        //  - policy backfill: original facts, CURRENT packs on 2026-09-01 (round-2 threshold 320000).
        val factCorrection = ReviewRequest(original.decisionId, null, "PINNED", FactsOverride(monthlyIncomeFen = 250000))
        val policyBackfill = ReviewRequest(original.decisionId, "2026-09-01", "CURRENT", null)
        val outcomes = runConcurrently(16) { i ->
            val isFactCorrection = i % 2 == 0
            isFactCorrection to (if (isFactCorrection) reviewService.review(factCorrection) else reviewService.review(policyBackfill))
        }
        val factReviews = outcomes.filter { it.first }.map { it.second }
        val policyReviews = outcomes.filter { !it.first }.map { it.second }

        // Each request replays idempotently to a single stable review row; the two never merge.
        val factId = factReviews.map { it.reviewId }.toSet()
        val policyId = policyReviews.map { it.reviewId }.toSet()
        assertEquals(1, factId.size, "all fact-correction replays collapse to one review")
        assertEquals(1, policyId.size, "all policy-backfill replays collapse to one review")
        assertNotEquals(factId.single(), policyId.single(), "the two distinct reviews must not merge")
        assertEquals(2, reviews.count())
        assertEquals(2, reviews.findByOriginal(original.decisionId).size)

        // The fact-correction review used its OWN fact version against the ORIGINAL policy snapshot:
        // corrected income within the baseline (280000) threshold, no round-2 pack in scope.
        val fc = factReviews.first()
        assertTrue(fc.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", fc.reasonCode)
        assertEquals("ORIGINAL_WITH_OVERRIDES", fc.factVersion.source)
        assertEquals(original.policySetHash, fc.policyVersion.policySetHash)
        assertTrue(fc.policyVersion.addedVsOriginal.isEmpty(), "PINNED review must not gain round-2 pack")
        assertTrue(fc.policyVersion.packs.none { it.packId == "LOC-RIVER-2026-02" })
        assertEquals(250000L, fc.factVersion.facts.monthlyIncomeFen)
        assertTrue(fc.factVersion.diff.any { it.field == "monthlyIncomeFen" && it.after == "250000" })
        assertEquals("LOC-RIVER-INCOME-2026-01", fc.decisiveRule.ruleId)

        // The policy-backfill review used the ORIGINAL facts against the round-2 policy snapshot:
        // original income 300000 within the round-2 (320000) threshold on 2026-09-01.
        val pb = policyReviews.first()
        assertTrue(pb.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", pb.reasonCode)
        assertEquals("ORIGINAL_SNAPSHOT", pb.factVersion.source)
        assertEquals(300000L, pb.factVersion.facts.monthlyIncomeFen)
        assertTrue(pb.factVersion.diff.isEmpty(), "backfill kept the original facts unchanged")
        assertTrue(pb.policyVersion.addedVsOriginal.contains("LOC-RIVER-2026-02"))
        assertEquals("LOC-RIVER-INCOME-2026-02", pb.decisiveRule.ruleId)

        // The two conclusions are genuinely distinct fact+policy versions, not a merged result.
        assertNotEquals(fc.factVersion.factsHash, pb.factVersion.factsHash)
        assertNotEquals(fc.policyVersion.policySetHash, pb.policyVersion.policySetHash)
        // Neither review rewrote the original snapshot.
        val originalNow = repos.second.first.findById(original.decisionId)!!
        assertFalse(originalNow.eligible)
        assertEquals(original.policySetHash, originalNow.policySetHash)
    }
}
