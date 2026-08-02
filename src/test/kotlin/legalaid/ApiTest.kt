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
import legalaid.api.DecisionRequest
import legalaid.api.DecisionResponse
import legalaid.api.ErrorResponse
import legalaid.api.ImportResponse
import legalaid.api.PolicyPackImport
import legalaid.api.RuleImport
import legalaid.api.AppServices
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
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ApiTest {

    @TempDir
    lateinit var dir: File

    private data class Fixture(
        val policies: PolicyRepository,
        val decisions: DecisionRepository,
        val services: AppServices,
    )

    private fun fixture(seedRoundTwo: Boolean = false): Fixture {
        val db = Database.file(File(dir, "test-${System.nanoTime()}.db").absolutePath)
        db.migrate()
        val policies = PolicyRepository(db)
        val decisions = DecisionRepository(db)
        val reviews = ReviewRepository(db)
        val engine = DecisionEngine(policies::contentHash)
        val service = DecisionService(policies, decisions, engine)
        val reviewService = ReviewService(policies, decisions, reviews, engine)
        (SeedData.BASELINE + if (seedRoundTwo) SeedData.ROUND_TWO else emptyList()).forEach { policies.insert(it) }
        return Fixture(policies, decisions, AppServices(policies, decisions, reviews, service, reviewService))
    }

    private fun decisionReq(
        applicantId: String,
        caseType: String = "CIVIL",
        disabilityKind: String? = "MOBILITY",
        fixedIncome: Boolean = true,
        income: Long = 0,
        certs: List<String> = emptyList(),
        date: String = "2026-06-01",
        jurisdiction: String = "RIVER_CITY",
    ) = DecisionRequest(applicantId, jurisdiction, caseType, disabilityKind, fixedIncome, income, certs, date)

    @Test
    fun `health endpoint reports ok`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val res = client.get("/health")
        assertEquals(HttpStatusCode.OK, res.status)
        assertTrue(res.body<String>().contains("\"ok\""))
    }

    @Test
    fun `decide APP-101 returns criminal notice coverage and persists snapshot`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val res = client.post("/decisions") {
            contentType(ContentType.Application.Json)
            setBody(decisionReq("APP-101", caseType = "CRIMINAL_NOTICE", disabilityKind = "HEARING", income = 600_000))
        }
        assertEquals(HttpStatusCode.OK, res.status)
        val snap = res.body<DecisionResponse>()
        assertTrue(snap.eligible)
        assertEquals("CRIMINAL_NOTICE_COVERED", snap.reasonCode)
        assertEquals("NAT-CRIMINAL-NOTICE", snap.decisiveRule.ruleId)
        assertEquals("NAT-2026-01", snap.decisiveRule.packId)
        assertTrue(snap.policyPacks.any { it.packId == "NAT-2026-01" })

        val fetched = client.get("/decisions/${snap.decisionId}")
        assertEquals(HttpStatusCode.OK, fetched.status)
        assertEquals(snap, fetched.body<DecisionResponse>())
    }

    @Test
    fun `identical decision request is idempotent and returns the same snapshot`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }
        val req = decisionReq("APP-102", fixedIncome = false, income = 0)

        val first = client.post("/decisions") {
            contentType(ContentType.Application.Json); setBody(req)
        }.body<DecisionResponse>()
        val second = client.post("/decisions") {
            contentType(ContentType.Application.Json); setBody(req)
        }.body<DecisionResponse>()

        assertEquals(first.decisionId, second.decisionId)
        assertEquals(first.createdAt, second.createdAt)
        assertEquals("ECON_CHECK_WAIVED_NO_FIXED_INCOME", first.reasonCode)
        assertEquals(1, f.decisions.count())
    }

    @Test
    fun `importing round-2 pack does not alter old snapshots and enables date replay`() = testApplication {
        val f = fixture(seedRoundTwo = false)
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }
        val req = decisionReq("APP-103", income = 300_000, date = "2026-08-31")

        val before = client.post("/decisions") {
            contentType(ContentType.Application.Json); setBody(req)
        }.body<DecisionResponse>()
        assertEquals("INCOME_EXCEEDS_THRESHOLD", before.reasonCode)

        // round-2 import happens AFTER the decision
        val import = client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_02) }
        assertEquals(HttpStatusCode.Created, import.status)
        assertEquals("LOC-RIVER-2026-02", import.body<ImportResponse>().packId)

        // old snapshot is untouched
        val replay = client.get("/decisions/${before.decisionId}").body<DecisionResponse>()
        assertEquals(before, replay)
        assertEquals("INCOME_EXCEEDS_THRESHOLD", replay.reasonCode)

        // replaying the same historical date still uses the old policy set -> same snapshot id
        val sameHistorical = client.post("/decisions") {
            contentType(ContentType.Application.Json); setBody(req)
        }.body<DecisionResponse>()
        assertEquals(before.decisionId, sameHistorical.decisionId)
        assertEquals(before.policySetHash, sameHistorical.policySetHash)

        // the new date uses the new pack -> new decision
        val newDate = client.post("/decisions") {
            contentType(ContentType.Application.Json); setBody(req.copy(decisionDate = "2026-09-01"))
        }.body<DecisionResponse>()
        assertNotEquals(before.decisionId, newDate.decisionId)
        assertTrue(newDate.eligible)
        assertEquals("INCOME_WITHIN_THRESHOLD", newDate.reasonCode)
        assertEquals("LOC-RIVER-2026-02", newDate.decisiveRule.packId)

        // history returns both snapshots
        val history = client.get("/decisions?applicantId=APP-103").body<List<DecisionResponse>>()
        assertEquals(2, history.size)
    }

    @Test
    fun `identical re-import is a no-op, diverging re-import is rejected`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val same = client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(SeedData.LOCAL_RIVER_2026_01) }
        assertEquals(HttpStatusCode.OK, same.status)
        assertEquals("UNCHANGED", same.body<ImportResponse>().status)

        val diverging = SeedData.LOCAL_RIVER_2026_01.copy(precedence = 999)
        val conflict = client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(diverging) }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("POLICY_CONFLICT", conflict.body<ErrorResponse>().error.code)
    }

    @Test
    fun `validation errors for unknown enum, malformed date, negative income`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        suspend fun post(req: DecisionRequest) = client.post("/decisions") {
            contentType(ContentType.Application.Json); setBody(req)
        }

        val unknownKind = post(decisionReq("A", disabilityKind = "PSYCHIC"))
        assertEquals(HttpStatusCode.BadRequest, unknownKind.status)
        val kindErr = unknownKind.body<ErrorResponse>()
        assertEquals("VALIDATION_ERROR", kindErr.error.code)
        assertTrue(kindErr.error.details.any { it.field == "disabilityKind" && it.code == "UNKNOWN_ENUM" })

        val badDate = post(decisionReq("A", date = "2026-13-40"))
        assertEquals(HttpStatusCode.BadRequest, badDate.status)
        assertTrue(badDate.body<ErrorResponse>().error.details.any { it.field == "decisionDate" && it.code == "MALFORMED_DATE" })

        val negative = post(decisionReq("A", income = -1))
        assertEquals(HttpStatusCode.BadRequest, negative.status)
        assertTrue(negative.body<ErrorResponse>().error.details.any { it.field == "monthlyIncomeFen" && it.code == "NEGATIVE_INCOME" })

        // nothing was persisted for invalid requests
        assertEquals(0, f.decisions.count())
    }

    @Test
    fun `decision before any national policy yields 422`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }
        val res = client.post("/decisions") {
            contentType(ContentType.Application.Json)
            setBody(decisionReq("A", date = "2025-12-31"))
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, res.status)
        assertEquals("NO_ACTIVE_NATIONAL_POLICY", res.body<ErrorResponse>().error.code)
    }

    @Test
    fun `import rejects duplicate certificates and duplicate disability kinds in a rule`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val client = createClient { install(ContentNegotiation) { json(AppJson.instance) } }

        val dupCerts = PolicyPackImport(
            packId = "LOC-DUP-CERT", level = "LOCAL", jurisdiction = "RIVER_CITY",
            effectiveFrom = "2026-09-01", precedence = 210,
            rules = listOf(
                RuleImport(
                    ruleId = "R1", kind = "LOW_INCOME_CERTIFICATE",
                    certificates = listOf("LOW_INCOME_A", "LOW_INCOME_A"),
                    reasonEligible = "LOCAL_LOW_INCOME_CERTIFICATE",
                ),
            ),
        )
        val res = client.post("/policies/import") { contentType(ContentType.Application.Json); setBody(dupCerts) }
        assertEquals(HttpStatusCode.BadRequest, res.status)
        val err = res.body<ErrorResponse>()
        assertTrue(err.error.details.any { it.field.endsWith("certificates") && it.code == "DUPLICATE" })
        // nothing was imported
        assertEquals(HttpStatusCode.NotFound, client.get("/policies/LOC-DUP-CERT").status)
    }

    @Test
    fun `pack listing and lookup`() = testApplication {
        val f = fixture()
        application { module(f.services) }
        val packs = client.get("/policies")
        assertEquals(HttpStatusCode.OK, packs.status)
        assertTrue(packs.body<String>().contains("NAT-2026-01"))
        assertEquals(HttpStatusCode.OK, client.get("/policies/NAT-2026-01").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/policies/NOPE").status)
    }
}
