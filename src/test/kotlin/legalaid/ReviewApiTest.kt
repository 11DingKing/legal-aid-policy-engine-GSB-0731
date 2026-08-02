package legalaid

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import legalaid.api.AppServices
import legalaid.api.DecisionRequest
import legalaid.api.DecisionResponse
import legalaid.api.FactsOverride
import legalaid.api.PolicyPackImport
import legalaid.api.ReviewRequest
import legalaid.api.ReviewResponse
import legalaid.api.RuleImport
import legalaid.api.module
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.seed.SeedData
import legalaid.support.AppJson
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewApiTest {
    lateinit var dir: File

    @AfterTest
    fun cleanup() {
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private val app103 = DecisionRequest(
        applicantId = "APP-103", jurisdiction = "RIVER_CITY", caseType = "CIVIL",
        disabilityKind = "MOBILITY", fixedIncome = true, monthlyIncomeFen = 300000,
        certificates = emptyList(), decisionDate = "2026-08-31",
    )

    private class Fixture(val services: AppServices)

    private fun fixture(): Fixture {
        dir = Files.createTempDirectory("legalaid-review").toFile()
        val db = Database("jdbc:sqlite:${File(dir, "test.db").absolutePath}")
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine { policies.contentHash(it) }
        SeedData.BASELINE.forEach { policies.insert(it) }
        return Fixture(AppServices(policies, decisions, reviews,
            DecisionService(policies, decisions, engine),
            ReviewService(policies, decisions, reviews, engine)))
    }

    private fun ApplicationTestBuilder.jsonClient() = createClient {
        install(ClientContentNegotiation) { json(AppJson.instance) }
    }

    private suspend fun decide(client: HttpClient, req: DecisionRequest): DecisionResponse =
        AppJson.instance.decodeFromString(
            client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req) }.bodyAsText())

    private suspend fun review(client: HttpClient, req: ReviewRequest): HttpResponse =
        client.post("/reviews") { contentType(ContentType.Application.Json); setBody(req) }

    private fun importBody(pack: legalaid.model.PolicyPack) = PolicyPackImport(
        packId = pack.packId, level = pack.level.name, jurisdiction = pack.jurisdiction,
        effectiveFrom = pack.effectiveFrom, effectiveTo = pack.effectiveTo,
        precedence = pack.precedence, supersedes = pack.supersedes,
        rules = pack.rules.map {
            RuleImport(it.ruleId, it.ruleVersion, it.kind.name, it.disabilityKinds.map { d -> d.name },
                it.thresholdFen, it.certificates.map { c -> c.name }, it.reasonEligible, it.reasonIneligible)
        },
    )

    @Test
    fun `policy-backfill review uses current packs with original facts`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103) // ineligible on 08-31 under baseline
        assertFalse(original.eligible)
        // Backfill round-2 pack, review on 2026-09-01 in CURRENT mode.
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(importBody(SeedData.LOCAL_RIVER_2026_02)) }
        val res = review(client, ReviewRequest(original.decisionId, "2026-09-01", "CURRENT", null))
        assertEquals(HttpStatusCode.Created, res.status)
        val review = AppJson.instance.decodeFromString<ReviewResponse>(res.bodyAsText())
        assertTrue(review.eligible)
        assertEquals("GRANTED", review.reasonTransition.transition)
        assertEquals("ORIGINAL_SNAPSHOT", review.factVersion.source)
        assertTrue(review.policyVersion.addedVsOriginal.contains("LOC-RIVER-2026-02"))
    }

    @Test
    fun `fact-correction review is pinned to the original policy set even after backfill`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103)
        assertFalse(original.eligible)
        // Backfill a pack that would matter, but review PINNED so it must not be used.
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(importBody(SeedData.LOCAL_RIVER_2026_02)) }
        // Correct income downward to within baseline threshold.
        val res = review(client, ReviewRequest(original.decisionId, null, "PINNED",
            FactsOverride(monthlyIncomeFen = 250000)))
        assertEquals(HttpStatusCode.Created, res.status)
        val review = AppJson.instance.decodeFromString<ReviewResponse>(res.bodyAsText())
        assertTrue(review.eligible)
        assertEquals("ORIGINAL_WITH_OVERRIDES", review.factVersion.source)
        assertEquals(original.policySetHash, review.policyVersion.policySetHash)
        assertTrue(review.policyVersion.addedVsOriginal.isEmpty())
        assertTrue(review.factVersion.diff.any { it.field == "monthlyIncomeFen" })
    }

    @Test
    fun `historical date replay after backfill still uses the old policy set`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103)
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(importBody(SeedData.LOCAL_RIVER_2026_02)) }
        // PINNED review at the original historical date must reproduce the original outcome.
        val res = review(client, ReviewRequest(original.decisionId, "2026-08-31", "PINNED", null))
        val review = AppJson.instance.decodeFromString<ReviewResponse>(res.bodyAsText())
        assertFalse(review.eligible)
        assertEquals(original.reasonCode, review.reasonCode)
        assertEquals("UNCHANGED", review.reasonTransition.transition)
    }

    @Test
    fun `reason chain is replayable - identical re-review reproduces the whole chain and is fetchable`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103)
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(importBody(SeedData.LOCAL_RIVER_2026_02)) }

        // A review combining a fact correction and a policy backfill produces a full reason chain.
        val req = ReviewRequest(original.decisionId, "2026-09-01", "CURRENT",
            FactsOverride(monthlyIncomeFen = 100000, certificates = listOf("LOW_INCOME_A")))
        val first = AppJson.instance.decodeFromString<ReviewResponse>(review(client, req).bodyAsText())

        // The chain references: original snapshot, round-2 local version, and its own fact version.
        assertEquals(original.decisionId, first.original.decisionId)
        assertEquals(original.reasonCode, first.original.reasonCode)
        assertTrue(first.policyVersion.addedVsOriginal.contains("LOC-RIVER-2026-02"))
        assertEquals("ORIGINAL_WITH_OVERRIDES", first.factVersion.source)
        assertTrue(first.trace.isNotEmpty())
        assertTrue(first.hitReasonCodes.contains(first.reasonCode))
        // A changed conclusion invalidates the original reason code.
        if (first.reasonCode != original.reasonCode) {
            assertTrue(first.invalidatedReasonCodes.contains(original.reasonCode))
        }

        // Replaying the identical request reproduces the entire chain byte-for-byte (idempotent).
        val second = AppJson.instance.decodeFromString<ReviewResponse>(review(client, req).bodyAsText())
        assertEquals(first.reviewId, second.reviewId)
        assertEquals(first.reasonCode, second.reasonCode)
        assertEquals(first.trace, second.trace)
        assertEquals(first.packSelection, second.packSelection)
        assertEquals(first.reasonTransition, second.reasonTransition)
        assertEquals(first.hitReasonCodes, second.hitReasonCodes)
        assertEquals(first.invalidatedReasonCodes, second.invalidatedReasonCodes)
        assertEquals(1, f.services.reviews.count())

        // The persisted snapshot fetched by id carries the same replayable chain.
        val stored = AppJson.instance.decodeFromString<ReviewResponse>(
            client.get("/reviews/${first.reviewId}").bodyAsText())
        assertEquals(first, stored)
        // Re-decoding the stored trace deterministically yields the same reason chain.
        assertEquals(first.trace.map { it.ruleId to it.outcome }, stored.trace.map { it.ruleId to it.outcome })
    }

    @Test
    fun `review replay is idempotent and fetches by id and by original`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103)
        val req = ReviewRequest(original.decisionId, null, "PINNED", FactsOverride(monthlyIncomeFen = 250000))
        val a = AppJson.instance.decodeFromString<ReviewResponse>(review(client, req).bodyAsText())
        val b = AppJson.instance.decodeFromString<ReviewResponse>(review(client, req).bodyAsText())
        assertEquals(a.reviewId, b.reviewId)
        assertEquals(1, f.services.reviews.count())
        val fetched = client.get("/reviews/${a.reviewId}")
        assertEquals(HttpStatusCode.OK, fetched.status)
        assertEquals(a.reviewId, AppJson.instance.decodeFromString<ReviewResponse>(fetched.bodyAsText()).reviewId)
        assertEquals(1, f.services.reviews.findByOriginal(original.decisionId).size)
    }

    @Test
    fun `snapshot hashes are verifiable and stable across imports`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103)
        val expectedFactsHash = legalaid.support.Hashing.sha256(AppJson.instance.encodeToString(original.facts))
        assertEquals(expectedFactsHash, original.factsHash)
        val expectedPolicyHash = legalaid.support.Hashing.sha256(
            original.policyPacks.sortedBy { it.packId }.joinToString("|") { "${it.packId}:${it.contentHash}" })
        assertEquals(expectedPolicyHash, original.policySetHash)
        // Importing a future pack does not change the persisted snapshot's hashes.
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(importBody(SeedData.LOCAL_RIVER_2026_02)) }
        val refetched = AppJson.instance.decodeFromString<DecisionResponse>(
            client.get("/decisions/${original.decisionId}").bodyAsText())
        assertEquals(original.factsHash, refetched.factsHash)
        assertEquals(original.policySetHash, refetched.policySetHash)
    }

    @Test
    fun `deterministic ordering of diffs, pack selection and policy diffs`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val original = decide(client, app103)
        client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(importBody(SeedData.LOCAL_RIVER_2026_02)) }
        val res = review(client, ReviewRequest(original.decisionId, "2026-09-01", "CURRENT",
            FactsOverride(monthlyIncomeFen = 100000, certificates = listOf("LOW_INCOME_A"))))
        val review = AppJson.instance.decodeFromString<ReviewResponse>(res.bodyAsText())
        assertEquals(review.factVersion.diff.map { it.field }, review.factVersion.diff.map { it.field }.sorted())
        assertEquals(review.policyVersion.addedVsOriginal, review.policyVersion.addedVsOriginal.sorted())
        assertEquals(review.packSelection.map { it.packId },
            review.packSelection.sortedWith(compareBy({ it.level }, { -it.precedence }, { it.packId })).map { it.packId })
    }

    @Test
    fun `review validation and not-found errors`() = testApplication {
        val f = fixture(); application { module(f.services) }
        val client = jsonClient()
        val notFound = review(client, ReviewRequest("nope", null, null, null))
        assertEquals(HttpStatusCode.NotFound, notFound.status)
        assertTrue(notFound.bodyAsText().contains("DECISION_NOT_FOUND"))

        val original = decide(client, app103)
        val badMode = review(client, ReviewRequest(original.decisionId, null, "SIDEWAYS", null))
        assertEquals(HttpStatusCode.UnprocessableEntity, badMode.status)
        assertTrue(badMode.bodyAsText().contains("UNKNOWN_ENUM"))

        val badOverride = review(client, ReviewRequest(original.decisionId, null, "PINNED",
            FactsOverride(monthlyIncomeFen = -1)))
        assertEquals(HttpStatusCode.UnprocessableEntity, badOverride.status)
        assertTrue(badOverride.bodyAsText().contains("NEGATIVE_INCOME"))
    }
}
