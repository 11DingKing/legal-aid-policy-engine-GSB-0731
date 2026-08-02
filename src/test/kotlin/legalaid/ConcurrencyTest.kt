package legalaid

import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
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
import legalaid.api.ImportResponse
import legalaid.api.module
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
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
        val service = DecisionService(policies, decisions, DecisionEngine(policies::contentHash))
        SeedData.BASELINE.forEach { policies.insert(it) }
        application { module(policies, decisions, service) }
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
        val service = DecisionService(policies, decisions, DecisionEngine(policies::contentHash))
        SeedData.BASELINE.forEach { policies.insert(it) }
        application { module(policies, decisions, service) }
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
}
