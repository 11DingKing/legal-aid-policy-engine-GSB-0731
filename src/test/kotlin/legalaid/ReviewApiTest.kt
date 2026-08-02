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
import legalaid.api.AppServices
import legalaid.api.DecisionRequest
import legalaid.api.DecisionResponse
import legalaid.api.ErrorResponse
import legalaid.api.FactsOverride
import legalaid.api.ReviewRequest
import legalaid.api.ReviewResponse
import legalaid.api.module
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.model.ApplicantFacts
import legalaid.seed.SeedData
import legalaid.support.AppJson
import legalaid.support.Hashing
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ReviewApiTest {

    @TempDir
    lateinit var dir: File

    private data class Fixture(
        val policies: PolicyRepository,
        val decisions: DecisionRepository,
        val reviews: ReviewRepository,
        val services: AppServices,
    )

    /** Round-1 world by default: NAT + LOC-RIVER-2026-01 (no round-2 pack yet). */
    private fun fixture(): Fixture {
        val db = Database.file(File(dir, "review-${System.nanoTime()}.db").absolutePath)
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine(policies::contentHash)
        val service = DecisionService(policies, decisions, engine)
        val reviewService = ReviewService(policies, decisions, reviews, engine)
        SeedData.BASELINE.forEach { policies.insert(it) }
        return Fixture(policies, decisions, reviews, AppServices(policies, decisions, reviews, service, reviewService))
    }

    private val app103 = DecisionRequest(
        applicantId = "APP-103", jurisdiction = "RIVER_CITY", caseType = "CIVIL",
        disabilityKind = "MOBILITY", fixedIncome = true, monthlyIncomeFen = 300_000,
        certificates = emptyList(), decisionDate = "2026-08-31",
    )

    private suspend fun decide(client: io.ktor.client.HttpClient, req: DecisionRequest): DecisionResponse =
        client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req) }
            .body<DecisionResponse>()

    private suspend fun review(client: io.ktor.client.HttpClient, req: ReviewRequest) =
        client.post("/reviews") { contentType(ContentType.Application.Json); setBody(req) }

    @Test
    fun `fact-correction review is pinned to the original policy set even after backfill`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val original = decide(client, app103)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", original.reasonCode)

        // policy backfill happens AFTER the original decision
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }

        val res = review(client, ReviewRequest(
            originalDecisionId = original.decisionId,
            factsOverride = FactsOverride(monthlyIncomeFen = 250_000),
        ))
        assertEquals(HttpStatusCode.OK, res.status)
        val rev = res.body<ReviewResponse>()

        // corrected facts alone flip the outcome under the ORIGINAL policy set (LOC-RIVER-2026-01)
        assertTrue(rev.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", rev.reasonCode)
        assertEquals("LOC-RIVER-INCOME-2026-01", rev.decisiveRule.ruleId)
        assertEquals("LOC-RIVER-2026-01", rev.decisiveRule.packId)
        // not merged with the backfilled round-2 pack
        assertEquals(original.policySetHash, rev.policyVersion.policySetHash)
        assertTrue(rev.policyVersion.addedVsOriginal.isEmpty())
        assertTrue(rev.policyVersion.removedVsOriginal.isEmpty())
        assertEquals("PINNED", rev.policyVersion.mode)

        // field-level diff: only income changed
        assertEquals("ORIGINAL_WITH_OVERRIDES", rev.factVersion.source)
        assertEquals(1, rev.factVersion.diff.size)
        assertEquals("monthlyIncomeFen", rev.factVersion.diff[0].field)
        assertEquals("300000", rev.factVersion.diff[0].before)
        assertEquals("250000", rev.factVersion.diff[0].after)
        assertNotEquals(original.factsHash, rev.factVersion.factsHash)

        // reason transition: original reason invalidated, new one hit
        assertEquals("GRANTED", rev.reasonTransition.transition)
        assertEquals(listOf("INCOME_EXCEEDS_THRESHOLD"), rev.invalidatedReasonCodes)
        assertEquals(listOf("INCOME_WITHIN_THRESHOLD"), rev.hitReasonCodes)

        // references: round-1 snapshot + both fact versions
        assertEquals(original.decisionId, rev.original.decisionId)
        assertEquals(original.factsHash, rev.original.factsHash)
        assertEquals("2026-08-31", rev.original.decisionDate)

        // original snapshot is untouched
        assertEquals(original, client.get("/decisions/${original.decisionId}").body<DecisionResponse>())
    }

    @Test
    fun `policy-backfill review uses current packs with original facts`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val original = decide(client, app103)
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }

        val res = review(client, ReviewRequest(
            originalDecisionId = original.decisionId,
            policyMode = "CURRENT",
            decisionDate = "2026-09-01",
        ))
        assertEquals(HttpStatusCode.OK, res.status)
        val rev = res.body<ReviewResponse>()

        // original facts (income 300000), round-2 pack governs 2026-09-01
        assertTrue(rev.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", rev.reasonCode)
        assertEquals("LOC-RIVER-2026-02", rev.decisiveRule.packId)
        assertEquals(300_000, rev.factVersion.facts.monthlyIncomeFen)
        assertEquals("ORIGINAL_SNAPSHOT", rev.factVersion.source)
        assertTrue(rev.factVersion.diff.isEmpty())
        assertEquals(original.factsHash, rev.factVersion.factsHash)

        // policy diff: round-2 added, round-1 local superseded
        assertEquals("CURRENT", rev.policyVersion.mode)
        assertEquals(listOf("LOC-RIVER-2026-02"), rev.policyVersion.addedVsOriginal)
        assertEquals(listOf("LOC-RIVER-2026-01"), rev.policyVersion.removedVsOriginal)
        assertNotEquals(original.policySetHash, rev.policyVersion.policySetHash)

        assertEquals("GRANTED", rev.reasonTransition.transition)
        assertEquals(listOf("INCOME_EXCEEDS_THRESHOLD"), rev.invalidatedReasonCodes)
        assertEquals(listOf("INCOME_WITHIN_THRESHOLD"), rev.hitReasonCodes)

        // a backfill review on the ORIGINAL date honestly keeps the old outcome:
        // LOC-RIVER-2026-02 is simply not active on 2026-08-31
        val sameDate = review(client, ReviewRequest(
            originalDecisionId = original.decisionId,
            policyMode = "CURRENT",
        )).body<ReviewResponse>()
        assertEquals("2026-08-31", sameDate.decisionDate)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", sameDate.reasonCode)
        assertEquals("UNCHANGED", sameDate.reasonTransition.transition)
        assertTrue(sameDate.invalidatedReasonCodes.isEmpty())
    }

    @Test
    fun `review replay is idempotent and fetches by id and by original`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val original = decide(client, app103)
        val req = ReviewRequest(originalDecisionId = original.decisionId, factsOverride = FactsOverride(monthlyIncomeFen = 250_000))
        val first = review(client, req).body<ReviewResponse>()
        val second = review(client, req).body<ReviewResponse>()
        assertEquals(first.reviewId, second.reviewId)
        assertEquals(first.createdAt, second.createdAt)
        assertEquals(1, f.reviews.count())

        assertEquals(first, client.get("/reviews/${first.reviewId}").body<ReviewResponse>())
        val list = client.get("/reviews?originalDecisionId=${original.decisionId}").body<List<ReviewResponse>>()
        assertEquals(1, list.size)
        assertEquals(first.reviewId, list[0].reviewId)
    }

    @Test
    fun `snapshot hashes are verifiable and stable across imports`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val original = decide(client, app103)
        // factsHash = sha256 of the canonical facts JSON stored in the snapshot
        val recomputedFacts = Hashing.sha256(
            AppJson.instance.encodeToString(ApplicantFacts.serializer(), original.facts)
        )
        assertEquals(recomputedFacts, original.factsHash)
        // policySetHash = sha256 over sorted packId:contentHash pairs
        val recomputedSet = Hashing.sha256(
            original.policyPacks.sortedBy { it.packId }.joinToString("|") { "${it.packId}:${it.contentHash}" }
        )
        assertEquals(recomputedSet, original.policySetHash)

        // after the round-2 import the stored snapshot keeps identical hashes
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }
        val reloaded = client.get("/decisions/${original.decisionId}").body<DecisionResponse>()
        assertEquals(recomputedFacts, reloaded.factsHash)
        assertEquals(recomputedSet, reloaded.policySetHash)
    }

    @Test
    fun `historical date replay after backfill still uses the old policy set`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val before = decide(client, app103)
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }

        val replay = decide(client, app103)
        assertEquals(before.decisionId, replay.decisionId)
        assertEquals(before.policySetHash, replay.policySetHash)
        assertTrue(replay.policyPacks.none { it.packId == "LOC-RIVER-2026-02" })
        assertEquals("LOC-RIVER-2026-01", replay.decisiveRule.packId)
    }

    @Test
    fun `deterministic ordering of diffs, pack selection and policy diffs`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val original = decide(client, app103)
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }

        // multi-field override: diff must follow the declared field order, not JSON order
        val rev = review(client, ReviewRequest(
            originalDecisionId = original.decisionId,
            policyMode = "CURRENT",
            decisionDate = "2026-09-01",
            factsOverride = FactsOverride(
                monthlyIncomeFen = 250_000,
                caseType = "ADMINISTRATIVE",
                certificates = listOf("LOW_INCOME_A"),
            ),
        )).body<ReviewResponse>()
        assertEquals(
            listOf("caseType", "monthlyIncomeFen", "certificates"),
            rev.factVersion.diff.map { it.field },
        )
        // pack selection is sorted by (level, jurisdiction, packId) on every response
        val sel = rev.packSelection
        assertEquals(sel.sortedWith(compareBy({ it.level }, { it.packId })), sel)
        // policy diffs are sorted
        assertEquals(rev.policyVersion.addedVsOriginal.sorted(), rev.policyVersion.addedVsOriginal)
        assertEquals(rev.policyVersion.removedVsOriginal.sorted(), rev.policyVersion.removedVsOriginal)
        // trace steps are strictly ordered
        assertEquals(rev.trace.indices.toList(), rev.trace.map { it.order - 1 })

        // byte-identical replay of the same review
        val again = review(client, ReviewRequest(
            originalDecisionId = original.decisionId,
            policyMode = "CURRENT",
            decisionDate = "2026-09-01",
            factsOverride = FactsOverride(
                monthlyIncomeFen = 250_000,
                caseType = "ADMINISTRATIVE",
                certificates = listOf("LOW_INCOME_A"),
            ),
        )).body<ReviewResponse>()
        assertEquals(rev, again)
    }

    @Test
    fun `review validation and not-found errors`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val original = decide(client, app103)

        val missing = review(client, ReviewRequest(originalDecisionId = "DEC-nope"))
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals("DECISION_NOT_FOUND", missing.body<ErrorResponse>().error.code)

        val badOverride = review(client, ReviewRequest(
            originalDecisionId = original.decisionId,
            factsOverride = FactsOverride(monthlyIncomeFen = -1, caseType = "WEIRD"),
        ))
        assertEquals(HttpStatusCode.BadRequest, badOverride.status)
        val details = badOverride.body<ErrorResponse>().error.details
        assertTrue(details.any { it.field == "factsOverride.monthlyIncomeFen" && it.code == "NEGATIVE_INCOME" })
        assertTrue(details.any { it.field == "factsOverride.caseType" && it.code == "UNKNOWN_ENUM" })

        val badMode = review(client, ReviewRequest(originalDecisionId = original.decisionId, policyMode = "LATEST"))
        assertEquals(HttpStatusCode.BadRequest, badMode.status)
        assertTrue(badMode.body<ErrorResponse>().error.details.any { it.field == "policyMode" })

        val badDate = review(client, ReviewRequest(originalDecisionId = original.decisionId, decisionDate = "2026-02-30"))
        assertEquals(HttpStatusCode.BadRequest, badDate.status)

        val tooEarly = review(client, ReviewRequest(originalDecisionId = original.decisionId, decisionDate = "2025-12-31"))
        assertEquals(HttpStatusCode.UnprocessableEntity, tooEarly.status)

        assertEquals(HttpStatusCode.NotFound, client.get("/reviews/REV-nope").status)
        // no review was persisted for failed requests
        assertEquals(0, f.reviews.count())
    }
}
