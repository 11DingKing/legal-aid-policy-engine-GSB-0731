package org.legalaid.api

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.legalaid.domain.DecisionSnapshot
import org.legalaid.newTestEnv
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiTest {

    private lateinit var env: org.legalaid.TestEnv

    @BeforeTest
    fun setUp() {
        env = newTestEnv()
    }

    @AfterTest
    fun tearDown() = env.close()

    private fun Application.testModule() {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
        }
        configureStatusPages()
        routing {
            healthRoutes(env.db, env.policyRepo)
            decisionRoutes(env.service, env.snapshots)
            policyRoutes(env.policyRepo)
            reviewRoutes(env.reviewService, env.reviewStore)
        }
    }

    @Test
    fun `health endpoint reports UP and seeded`() = testApplication {
        application { testModule() }
        client.get("/health").apply {
            assertEquals(HttpStatusCode.OK, status)
            val body = bodyAsText()
            assertTrue(body.contains("\"status\":\"UP\""))
            assertTrue(body.contains("\"seeded\":true"))
        }
    }

    @Test
    fun `decision endpoint returns eligible for APP-101`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId": "APP-101",
                  "jurisdiction": "RIVER_CITY",
                  "decisionDate": "2026-06-15",
                  "disabilityKind": "HEARING",
                  "hasDisability": true,
                  "fixedIncome": true,
                  "monthlyIncomeFen": 600000,
                  "caseType": "CRIMINAL_NOTICE"
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = resp.bodyAsText()
        assertTrue(body.contains("\"result\":\"ELIGIBLE\""))
        assertTrue(body.contains("CRIMINAL_NOTICE_COVERED"))
        assertTrue(body.contains("NAT-CRIMINAL-NOTICE"))
        assertTrue(body.contains("NAT-2026-01"))
    }

    @Test
    fun `decision endpoint returns validation error for unknown disability`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId": "APP-BAD",
                  "jurisdiction": "RIVER_CITY",
                  "decisionDate": "2026-06-15",
                  "disabilityKind": "WINGED",
                  "hasDisability": true,
                  "fixedIncome": true,
                  "caseType": "CIVIL"
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("Unknown disability kind"))
    }

    @Test
    fun `decision endpoint rejects negative income`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId": "APP-NEG",
                  "jurisdiction": "RIVER_CITY",
                  "decisionDate": "2026-06-15",
                  "hasDisability": true,
                  "fixedIncome": true,
                  "monthlyIncomeFen": -10,
                  "caseType": "CIVIL"
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("negative", ignoreCase = true))
    }

    @Test
    fun `decision endpoint rejects malformed date`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId": "APP-DATE",
                  "jurisdiction": "RIVER_CITY",
                  "decisionDate": "2026/06/15",
                  "hasDisability": true,
                  "fixedIncome": true,
                  "caseType": "CIVIL"
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("Malformed date", ignoreCase = true))
    }

    @Test
    fun `policy gap returns 422`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId": "APP-GAP",
                  "jurisdiction": "RIVER_CITY",
                  "decisionDate": "2020-01-01",
                  "hasDisability": true,
                  "fixedIncome": true,
                  "caseType": "CIVIL"
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, resp.status)
        assertTrue(resp.bodyAsText().contains("No applicable national policy"))
    }

    @Test
    fun `can retrieve a persisted snapshot by id`() = testApplication {
        application { testModule() }
        val create = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId": "APP-FETCH",
                  "jurisdiction": "RIVER_CITY",
                  "decisionDate": "2026-09-01",
                  "disabilityKind": "MOBILITY",
                  "hasDisability": true,
                  "fixedIncome": true,
                  "monthlyIncomeFen": 300000,
                  "caseType": "CIVIL"
                }
                """.trimIndent()
            )
        }
        val snapshot = Json.decodeFromString<DecisionSnapshot>(create.bodyAsText())
        val fetched = client.get("/api/v1/decisions/${snapshot.snapshotId}")
        assertEquals(HttpStatusCode.OK, fetched.status)
        val body = fetched.bodyAsText()
        assertTrue(body.contains(snapshot.snapshotId))
        assertTrue(body.contains("INCOME_WITHIN_THRESHOLD"))
    }

    @Test
    fun `list decisions by application`() = testApplication {
        application { testModule() }
        repeat(2) { i ->
            client.post("/api/v1/decisions") {
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "applicationId": "APP-LIST",
                      "jurisdiction": "RIVER_CITY",
                      "decisionDate": "${if (i == 0) "2026-02-15" else "2026-09-01"}",
                      "disabilityKind": "MOBILITY",
                      "hasDisability": true,
                      "fixedIncome": true,
                      "monthlyIncomeFen": 300000,
                      "caseType": "CIVIL"
                    }
                    """.trimIndent()
                )
            }
        }
        val resp = client.get("/api/v1/applications/APP-LIST/decisions")
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = resp.bodyAsText()
        assertTrue(body.contains("APP-LIST"))
        assertTrue(body.contains("SNAP-"))
    }

    @Test
    fun `import policy endpoint creates a new version`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/policies/import") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "id": "LOC-TEST-NEW",
                  "scope": "LOCAL",
                  "jurisdiction": "RIVER_CITY",
                  "precedence": 800,
                  "effectiveFrom": "2035-01-01",
                  "rules": [
                    { "id": "LT-TH", "ruleType": "INCOME_THRESHOLD", "thresholdFen": 400000 }
                  ]
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.Created, resp.status)
        val body = resp.bodyAsText()
        assertTrue(body.contains("LOC-TEST-NEW"))
        assertTrue(body.contains("\"version\":1"))
    }

    @Test
    fun `import rejects narrowing local policy`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/policies/import") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "id": "LOC-NARROW-API",
                  "scope": "LOCAL",
                  "jurisdiction": "RIVER_CITY",
                  "precedence": 810,
                  "effectiveFrom": "2035-06-01",
                  "rules": [
                    { "id": "LN-TH", "ruleType": "INCOME_THRESHOLD", "thresholdFen": 1000 }
                  ]
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("narrow", ignoreCase = true))
    }

    @Test
    fun `policies list returns seed packs`() = testApplication {
        application { testModule() }
        val resp = client.get("/api/v1/policies")
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = resp.bodyAsText()
        assertTrue(body.contains("NAT-2026-01"))
        assertTrue(body.contains("LOC-RIVER-2026-01"))
        assertTrue(body.contains("LOC-RIVER-2026-02"))
    }

    @Test
    fun `importing same explicit version with different content returns 409 conflict`() = testApplication {
        application { testModule() }
        val first = client.post("/api/v1/policies/import") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "id": "LOC-API-CONFLICT",
                  "scope": "LOCAL",
                  "jurisdiction": "RIVER_CITY",
                  "precedence": 820,
                  "version": 1,
                  "effectiveFrom": "2036-01-01",
                  "rules": [
                    { "id": "AC-TH", "ruleType": "INCOME_THRESHOLD", "thresholdFen": 300000 }
                  ]
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.Created, first.status)

        val second = client.post("/api/v1/policies/import") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "id": "LOC-API-CONFLICT",
                  "scope": "LOCAL",
                  "jurisdiction": "RIVER_CITY",
                  "precedence": 820,
                  "version": 1,
                  "effectiveFrom": "2036-01-01",
                  "rules": [
                    { "id": "AC-TH", "ruleType": "INCOME_THRESHOLD", "thresholdFen": 400000 }
                  ]
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.Conflict, second.status)
        assertTrue(second.bodyAsText().contains("different content hash", ignoreCase = true))
    }

    @Test
    fun `importing narrowing criminal-notice clause returns 400`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/policies/import") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "id": "LOC-API-NARROW-CRIM",
                  "scope": "LOCAL",
                  "jurisdiction": "RIVER_CITY",
                  "precedence": 830,
                  "effectiveFrom": "2026-01-01",
                  "rules": [
                    {
                      "id": "NC-CRIM",
                      "ruleType": "CRIMINAL_NOTICE",
                      "coveredDisabilityKinds": ["HEARING", "SPEECH"],
                      "coveredCaseTypes": ["CRIMINAL_NOTICE"]
                    }
                  ]
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.BadRequest, resp.status)
        assertTrue(resp.bodyAsText().contains("VISION", ignoreCase = true))
    }

    @Test
    fun `review endpoint returns fact correction with field diffs`() = testApplication {
        application { testModule() }
        val create = client.post("/api/v1/decisions") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "applicationId":"APP-REV","jurisdiction":"RIVER_CITY","decisionDate":"2026-08-31",
                  "disabilityKind":"MOBILITY","hasDisability":true,"fixedIncome":true,
                  "monthlyIncomeFen":300000,"caseType":"CIVIL"
                }
                """.trimIndent()
            )
        }
        val snapshot = kotlinx.serialization.json.Json.decodeFromString<
            org.legalaid.domain.DecisionSnapshot>(create.bodyAsText())

        val review = client.post("/api/v1/reviews") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "originalSnapshotId":"${snapshot.snapshotId}",
                  "reviewDate":"2026-08-31",
                  "correctedFacts":{
                    "applicationId":"APP-REV","jurisdiction":"RIVER_CITY",
                    "disabilityKind":"MOBILITY","hasDisability":true,"fixedIncome":true,
                    "monthlyIncomeFen":250000,"caseType":"CIVIL"
                  }
                }
                """.trimIndent()
            )
        }
        assertEquals(HttpStatusCode.OK, review.status)
        val body = review.bodyAsText()
        assertTrue(body.contains("\"reviewResult\":\"ELIGIBLE\""))
        assertTrue(body.contains("INCOME_WITHIN_THRESHOLD"))
        assertTrue(body.contains("\"factCorrected\":true"))
        assertTrue(body.contains("monthlyIncomeFen"))
        assertTrue(body.contains("300000"))
        assertTrue(body.contains("250000"))
    }

    @Test
    fun `review endpoint returns 404 for nonexistent original snapshot`() = testApplication {
        application { testModule() }
        val resp = client.post("/api/v1/reviews") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"originalSnapshotId":"SNAP-NOPE","reviewDate":"2026-08-31"}"""
            )
        }
        assertEquals(HttpStatusCode.NotFound, resp.status)
    }
}
