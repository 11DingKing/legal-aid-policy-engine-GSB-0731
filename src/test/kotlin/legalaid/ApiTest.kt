package legalaid

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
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
import legalaid.api.ImportResponse
import legalaid.api.PolicyPackImport
import legalaid.api.PolicyPackResponse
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ApiTest {
    lateinit var dir: File

    @AfterTest
    fun cleanup() {
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private class Fixture(val services: AppServices, val db: Database)

    private fun fixture(seed: Boolean): Fixture {
        dir = Files.createTempDirectory("legalaid-api").toFile()
        val db = Database("jdbc:sqlite:${File(dir, "test.db").absolutePath}")
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine { policies.contentHash(it) }
        if (seed) SeedData.BASELINE.forEach { policies.insert(it) }
        return Fixture(
            AppServices(policies, decisions, reviews,
                DecisionService(policies, decisions, engine),
                ReviewService(policies, decisions, reviews, engine)),
            db,
        )
    }

    private fun ApplicationTestBuilder.jsonClient() = createClient {
        install(ClientContentNegotiation) { json(AppJson.instance) }
    }

    private fun decisionReq(
        applicantId: String,
        jurisdiction: String,
        caseType: String,
        fixedIncome: Boolean,
        monthlyIncomeFen: Long,
        certificates: List<String>,
        disabilityKind: String?,
        decisionDate: String,
    ) = DecisionRequest(applicantId, jurisdiction, caseType, disabilityKind, fixedIncome, monthlyIncomeFen, certificates, decisionDate)

    private fun importPackBody(pack: legalaid.model.PolicyPack) = PolicyPackImport(
        packId = pack.packId, level = pack.level.name, jurisdiction = pack.jurisdiction,
        effectiveFrom = pack.effectiveFrom, effectiveTo = pack.effectiveTo,
        precedence = pack.precedence, supersedes = pack.supersedes,
        rules = pack.rules.map {
            RuleImport(it.ruleId, it.ruleVersion, it.kind.name, it.disabilityKinds.map { d -> d.name },
                it.thresholdFen, it.certificates.map { c -> c.name }, it.reasonEligible, it.reasonIneligible)
        },
    )

    @Test
    fun `health endpoint reports ok`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val res = client.get("/health")
        assertEquals(HttpStatusCode.OK, res.status)
        val body = Json.parseToJsonElement(res.bodyAsText()).jsonObject
        assertEquals("ok", body["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun `decide APP-101 returns criminal notice coverage and persists snapshot`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val client = jsonClient()
        val req = decisionReq("APP-101", "RIVER_CITY", "CRIMINAL_NOTICE", true, 600000, emptyList(), "HEARING", "2026-09-15")
        val res = client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req) }
        assertEquals(HttpStatusCode.Created, res.status)
        val body = AppJson.instance.decodeFromString<DecisionResponse>(res.bodyAsText())
        assertTrue(body.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", body.reasonCode)
        // Snapshot persisted and retrievable by id.
        val fetched = client.get("/decisions/${body.decisionId}")
        assertEquals(HttpStatusCode.OK, fetched.status)
        val again = AppJson.instance.decodeFromString<DecisionResponse>(fetched.bodyAsText())
        assertEquals(body.decisionId, again.decisionId)
    }

    @Test
    fun `identical decision request is idempotent and returns the same snapshot`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val client = jsonClient()
        val req = decisionReq("APP-X", "RIVER_CITY", "CIVIL", true, 270000, emptyList(), null, "2026-03-01")
        val a = AppJson.instance.decodeFromString<DecisionResponse>(
            client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req) }.bodyAsText())
        val b = AppJson.instance.decodeFromString<DecisionResponse>(
            client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req) }.bodyAsText())
        assertEquals(a.decisionId, b.decisionId)
        assertEquals(1, f.services.decisions.count())
    }

    @Test
    fun `importing round-2 pack does not alter old snapshots and enables date replay`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val client = jsonClient()
        // Decide APP-103 on 2026-08-31 -> exceeds 280000.
        val req0831 = decisionReq("APP-103", "RIVER_CITY", "CIVIL", true, 300000, emptyList(), "MOBILITY", "2026-08-31")
        val before = AppJson.instance.decodeFromString<DecisionResponse>(
            client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req0831) }.bodyAsText())
        assertFalse(before.eligible)

        // Import round-2 pack (effective 2026-09-01).
        val imp = client.post("/policies/import") {
            contentType(ContentType.Application.Json); setBody(importPackBody(SeedData.LOCAL_RIVER_2026_02))
        }
        assertEquals(HttpStatusCode.Created, imp.status)

        // Replaying the 08-31 decision is unchanged (round-2 not active then) -> same snapshot id.
        val replay = AppJson.instance.decodeFromString<DecisionResponse>(
            client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req0831) }.bodyAsText())
        assertEquals(before.decisionId, replay.decisionId)
        assertEquals(before.policySetHash, replay.policySetHash)

        // Deciding on 2026-09-01 now uses round-2 (threshold 320000) -> eligible, NEW snapshot.
        val req0901 = decisionReq("APP-103", "RIVER_CITY", "CIVIL", true, 300000, emptyList(), "MOBILITY", "2026-09-01")
        val after = AppJson.instance.decodeFromString<DecisionResponse>(
            client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req0901) }.bodyAsText())
        assertTrue(after.eligible)
        assertNotEquals(before.decisionId, after.decisionId)
    }

    @Test
    fun `identical re-import is a no-op, diverging re-import is rejected`() = testApplication {
        val f = fixture(seed = false)
        application { module(f.services) }
        val client = jsonClient()
        val first = client.post("/policies/import") {
            contentType(ContentType.Application.Json); setBody(importPackBody(SeedData.NATIONAL))
        }
        assertEquals(HttpStatusCode.Created, first.status)
        // Byte-identical re-import -> UNCHANGED / 200.
        val same = client.post("/policies/import") {
            contentType(ContentType.Application.Json); setBody(importPackBody(SeedData.NATIONAL))
        }
        assertEquals(HttpStatusCode.OK, same.status)
        assertEquals("UNCHANGED", AppJson.instance.decodeFromString<ImportResponse>(same.bodyAsText()).status)
        // Diverging content for the same pack_id -> 409.
        val diverged = importPackBody(SeedData.NATIONAL).copy(precedence = 101)
        val conflict = client.post("/policies/import") {
            contentType(ContentType.Application.Json); setBody(diverged)
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
    }

    @Test
    fun `validation errors for unknown enum, malformed date, negative income`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val client = jsonClient()
        val bad = decisionReq("APP", "RIVER_CITY", "NOT_A_CASE", true, -5, emptyList(), "XRAY_VISION", "2026-13-40")
        val res = client.post("/decisions") { contentType(ContentType.Application.Json); setBody(bad) }
        assertEquals(HttpStatusCode.UnprocessableEntity, res.status)
        val body = Json.parseToJsonElement(res.bodyAsText()).jsonObject["error"]!!.jsonObject
        assertEquals("VALIDATION_ERROR", body["code"]!!.jsonPrimitive.content)
        val codes = body["details"]!!.let { it.toString() }
        assertTrue(codes.contains("UNKNOWN_ENUM"))
        assertTrue(codes.contains("MALFORMED_DATE"))
        assertTrue(codes.contains("NEGATIVE_INCOME"))
    }

    @Test
    fun `decision before any national policy yields 422`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val client = jsonClient()
        val req = decisionReq("APP", "RIVER_CITY", "CIVIL", true, 100000, emptyList(), null, "2025-12-31")
        val res = client.post("/decisions") { contentType(ContentType.Application.Json); setBody(req) }
        assertEquals(HttpStatusCode.UnprocessableEntity, res.status)
        assertTrue(res.bodyAsText().contains("NO_ACTIVE_NATIONAL_POLICY"))
    }

    @Test
    fun `import rejects duplicate certificates and duplicate disability kinds in a rule`() = testApplication {
        val f = fixture(seed = false)
        application { module(f.services) }
        val client = jsonClient()
        val dupKinds = PolicyPackImport(
            packId = "BAD-1", level = "NATIONAL", jurisdiction = null, effectiveFrom = "2026-01-01",
            effectiveTo = null, precedence = 100, supersedes = null,
            rules = listOf(RuleImport("R", 1, "CRIMINAL_NOTICE_COVERAGE",
                listOf("VISION", "VISION"), null, emptyList(), "CRIMINAL_NOTICE_COVERED", null)),
        )
        val r1 = client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(dupKinds) }
        assertEquals(HttpStatusCode.UnprocessableEntity, r1.status)
        assertTrue(r1.bodyAsText().contains("DUPLICATE"))

        val dupCerts = PolicyPackImport(
            packId = "BAD-2", level = "LOCAL", jurisdiction = "RIVER_CITY", effectiveFrom = "2026-01-01",
            effectiveTo = null, precedence = 100, supersedes = null,
            rules = listOf(RuleImport("R", 1, "LOW_INCOME_CERTIFICATE",
                emptyList(), null, listOf("LOW_INCOME_A", "LOW_INCOME_A"), "LOCAL_LOW_INCOME_CERTIFICATE", null)),
        )
        val r2 = client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(dupCerts) }
        assertEquals(HttpStatusCode.UnprocessableEntity, r2.status)
        assertTrue(r2.bodyAsText().contains("DUPLICATE"))
    }

    @Test
    fun `pack listing and lookup`() = testApplication {
        val f = fixture(seed = true)
        application { module(f.services) }
        val client = jsonClient()
        val list = client.get("/policies")
        assertEquals(HttpStatusCode.OK, list.status)
        val packs = AppJson.instance.decodeFromString<List<PolicyPackResponse>>(list.bodyAsText())
        assertEquals(2, packs.size)
        val one = client.get("/policies/NAT-2026-01")
        assertEquals(HttpStatusCode.OK, one.status)
        val p = AppJson.instance.decodeFromString<PolicyPackResponse>(one.bodyAsText())
        assertEquals("NAT-2026-01", p.packId)
        val missing = client.get("/policies/DOES-NOT-EXIST")
        assertEquals(HttpStatusCode.NotFound, missing.status)
    }
}
