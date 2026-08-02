package legalaid

import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import legalaid.api.DecisionRequest
import legalaid.api.DecisionResponse
import legalaid.api.FactsOverride
import legalaid.api.ImportResponse
import legalaid.api.ReviewRequest
import legalaid.api.ReviewResponse
import legalaid.api.AppServices
import legalaid.api.module
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.model.PolicyPack
import legalaid.seed.SeedData
import legalaid.support.AppJson
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConcurrencyTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `concurrent identical decisions collapse to one immutable snapshot`() = testApplication {
        val db = Database.file(File(dir, "concurrent.db").absolutePath)
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine(policies::contentHash)
        val service = DecisionService(policies, decisions, engine)
        SeedData.BASELINE.forEach { policies.insert(it) }
        application { module(AppServices(policies, decisions, reviews, service, ReviewService(policies, decisions, reviews, engine))) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val req = DecisionRequest(
            applicantId = "APP-CONCURRENT",
            jurisdiction = "RIVER_CITY",
            caseType = "CIVIL",
            disabilityKind = "MOBILITY",
            fixedIncome = true,
            monthlyIncomeFen = 250_000,
            certificates = emptyList(),
            decisionDate = "2026-06-01",
        )

        val results = runBlocking {
            (1..24).map {
                async(Dispatchers.Default) {
                    client.post("/decisions") {
                        contentType(ContentType.Application.Json); setBody(req)
                    }.body<DecisionResponse>()
                }
            }.awaitAll()
        }

        val ids = results.map { it.decisionId }.toSet()
        assertEquals(1, ids.size, "all concurrent requests must converge to the same snapshot")
        assertEquals(1, decisions.count())
        assertEquals("INCOME_WITHIN_THRESHOLD", results.first().reasonCode)
    }

    @Test
    fun `concurrent imports of the same pack - exactly one content hash becomes effective`() = testApplication {
        val db = Database.file(File(dir, "concurrent-import.db").absolutePath)
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine(policies::contentHash)
        val service = DecisionService(policies, decisions, engine)
        SeedData.BASELINE.forEach { policies.insert(it) }
        application { module(AppServices(policies, decisions, reviews, service, ReviewService(policies, decisions, reviews, engine))) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val identical = SeedData.LOCAL_RIVER_2026_02
        val diverging = SeedData.LOCAL_RIVER_2026_02.copy(precedence = 999)

        suspend fun import(pack: PolicyPack): Pair<HttpStatusCode, String?> {
            val res = client.post("/policies/import") {
                contentType(ContentType.Application.Json); setBody(pack)
            }
            return if (res.status == HttpStatusCode.Created || res.status == HttpStatusCode.OK) {
                res.status to res.body<ImportResponse>().contentHash
            } else {
                res.status to null
            }
        }

        val outcomes = runBlocking {
            ((1..16).map { async(Dispatchers.Default) { import(identical) } } +
                async(Dispatchers.Default) { import(diverging) }).awaitAll()
        }

        // exactly one version of the pack was committed; one content hash is effective
        val stored = policies.list().filter { it.pack.packId == "LOC-RIVER-2026-02" }
        assertEquals(1, stored.size, "concurrent imports must not create two versions of one pack")
        val effectiveHash = stored.first().contentHash

        val successes = outcomes.filter { it.second != null }
        val conflicts = outcomes.filter { it.first == HttpStatusCode.Conflict }
        assertTrue(successes.isNotEmpty())
        assertTrue(conflicts.isNotEmpty(), "the diverging content must lose against the committed version")
        assertTrue(successes.all { it.second == effectiveHash }, "every accepted import agrees on the effective hash")
        // at most one request actually created the row; the rest were idempotent no-ops
        assertEquals(1, successes.count { it.first == HttpStatusCode.Created })
    }

    @Test
    fun `concurrent fact-correction and policy-backfill reviews coexist without merging`() = testApplication {
        val db = Database.file(File(dir, "concurrent-review.db").absolutePath)
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine(policies::contentHash)
        val service = DecisionService(policies, decisions, engine)
        SeedData.BASELINE.forEach { policies.insert(it) }
        application { module(AppServices(policies, decisions, reviews, service, ReviewService(policies, decisions, reviews, engine))) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        // round-1 original decision for APP-103
        val original = client.post("/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                DecisionRequest(
                    applicantId = "APP-103", jurisdiction = "RIVER_CITY", caseType = "CIVIL",
                    disabilityKind = "MOBILITY", fixedIncome = true, monthlyIncomeFen = 300_000,
                    certificates = emptyList(), decisionDate = "2026-08-31",
                ),
            )
        }.body<DecisionResponse>()
        assertEquals("INCOME_EXCEEDS_THRESHOLD", original.reasonCode)

        // policy backfill arrives AFTER the original decision
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }

        val correction = ReviewRequest(
            originalDecisionId = original.decisionId,
            factsOverride = FactsOverride(monthlyIncomeFen = 250_000),
        )
        val backfill = ReviewRequest(
            originalDecisionId = original.decisionId,
            policyMode = "CURRENT",
            decisionDate = "2026-09-01",
        )

        suspend fun postReview(req: ReviewRequest): ReviewResponse =
            client.post("/reviews") { contentType(ContentType.Application.Json); setBody(req) }.body()

        val outcomes = runBlocking {
            ((1..8).map { async(Dispatchers.Default) { postReview(correction) } } +
                (1..8).map { async(Dispatchers.Default) { postReview(backfill) } }).awaitAll()
        }

        // exactly two coexisting conclusions — one per (fact version, policy set) pair
        val byId = outcomes.groupBy { it.reviewId }
        assertEquals(2, byId.size, "fact correction and policy backfill must not be merged into one review")
        assertEquals(2, reviews.count())

        val correctionReview = byId.values.first { it[0].factVersion.facts.monthlyIncomeFen == 250_000L }[0]
        val backfillReview = byId.values.first { it[0].factVersion.facts.monthlyIncomeFen == 300_000L }[0]

        // correction: new facts under the ORIGINAL policy versions (LOC-RIVER-2026-01)
        assertTrue(correctionReview.eligible)
        assertEquals("LOC-RIVER-2026-01", correctionReview.decisiveRule.packId)
        assertEquals(original.policySetHash, correctionReview.policyVersion.policySetHash)
        assertEquals("ORIGINAL_WITH_OVERRIDES", correctionReview.factVersion.source)
        assertEquals(listOf("monthlyIncomeFen"), correctionReview.factVersion.diff.map { it.field })

        // backfill: original facts under the round-2 policy version, at the new review date
        assertTrue(backfillReview.eligible)
        assertEquals("LOC-RIVER-2026-02", backfillReview.decisiveRule.packId)
        assertEquals(original.factsHash, backfillReview.factVersion.factsHash)
        assertTrue(backfillReview.factVersion.diff.isEmpty())
        assertEquals(listOf("LOC-RIVER-2026-02"), backfillReview.policyVersion.addedVsOriginal)

        // concurrent identical reviews are idempotent replays of the same row
        assertEquals(8, outcomes.count { it.reviewId == correctionReview.reviewId })
        assertEquals(8, outcomes.count { it.reviewId == backfillReview.reviewId })

        // the original snapshot was never rewritten
        val reloaded = client.get("/decisions/${original.decisionId}").body<DecisionResponse>()
        assertEquals(original, reloaded)
    }
}
