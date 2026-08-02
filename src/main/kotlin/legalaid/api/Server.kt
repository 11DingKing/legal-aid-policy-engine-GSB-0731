package legalaid.api

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import legalaid.db.DecisionRepository
import legalaid.db.ImportResult
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.support.AppJson

/** Wiring bundle handed to the Ktor module so the same services can be shared in tests. */
class AppServices(
    val policies: PolicyRepository,
    val decisions: DecisionRepository,
    val reviews: ReviewRepository,
    val decisionService: DecisionService,
    val reviewService: ReviewService,
)

private fun PolicyRepository.PackRow.toResponse(): PolicyPackResponse = PolicyPackResponse(
    packId = pack.packId,
    level = pack.level.name,
    jurisdiction = pack.jurisdiction,
    effectiveFrom = pack.effectiveFrom,
    effectiveTo = pack.effectiveTo,
    precedence = pack.precedence,
    supersedes = pack.supersedes,
    rules = pack.rules.map { r ->
        RuleImport(
            ruleId = r.ruleId,
            ruleVersion = r.ruleVersion,
            kind = r.kind.name,
            disabilityKinds = r.disabilityKinds.map { it.name }.sorted(),
            thresholdFen = r.thresholdFen,
            certificates = r.certificates.map { it.name }.sorted(),
            reasonEligible = r.reasonEligible,
            reasonIneligible = r.reasonIneligible,
        )
    },
    contentHash = contentHash,
    importedAt = importedAt,
)

fun Application.module(services: AppServices) {
    install(ContentNegotiation) { json(AppJson.instance) }

    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respond(
                HttpStatusCode.fromValue(cause.status),
                ErrorResponse(ErrorBody(cause.code, cause.message, cause.details)),
            )
        }
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(ErrorBody("INTERNAL_ERROR", cause.message ?: "unexpected error")),
            )
        }
    }

    routing {
        get("/health") {
            call.respond(JsonObject(mapOf("status" to JsonPrimitive("ok"))))
        }

        route("/policies") {
            get {
                call.respond(services.policies.list().map { it.toResponse() })
            }
            get("/{packId}") {
                val packId = call.parameters["packId"]!!
                val found = services.policies.find(packId)
                    ?: throw ApiException(404, "PACK_NOT_FOUND", "pack $packId not found")
                val row = services.policies.list().first { it.pack.packId == packId }
                call.respond(row.toResponse())
            }
            post("/import") {
                val body = call.receive<PolicyPackImport>()
                val pack = PolicyPackValidator.validate(body)
                val result = services.policies.insert(pack)
                val status = when (result) {
                    is ImportResult.Created -> "CREATED"
                    is ImportResult.Unchanged -> "UNCHANGED"
                }
                val http = if (result is ImportResult.Created) HttpStatusCode.Created else HttpStatusCode.OK
                call.respond(http, ImportResponse(pack.packId, status, result.contentHash))
            }
        }

        route("/decisions") {
            post {
                val req = call.receive<DecisionRequest>()
                call.respond(HttpStatusCode.Created, services.decisionService.decide(req))
            }
            get("/{decisionId}") {
                val id = call.parameters["decisionId"]!!
                val found = services.decisions.findById(id)
                    ?: throw ApiException(404, "DECISION_NOT_FOUND", "decision $id not found")
                call.respond(found)
            }
        }

        route("/reviews") {
            post {
                val req = call.receive<ReviewRequest>()
                call.respond(HttpStatusCode.Created, services.reviewService.review(req))
            }
            get("/{reviewId}") {
                val id = call.parameters["reviewId"]!!
                val found = services.reviews.findById(id)
                    ?: throw ApiException(404, "REVIEW_NOT_FOUND", "review $id not found")
                call.respond(found)
            }
        }
    }
}
