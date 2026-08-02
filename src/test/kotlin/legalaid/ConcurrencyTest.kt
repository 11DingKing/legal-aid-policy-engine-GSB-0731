package legalaid

import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import legalaid.api.DecisionRequest
import legalaid.api.DecisionResponse
import legalaid.api.module
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
import legalaid.seed.SeedData
import legalaid.support.AppJson
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
