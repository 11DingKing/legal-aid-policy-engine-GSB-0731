package legalaid.api

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import legalaid.db.DecisionRepository
import legalaid.db.ImportResult
import legalaid.db.PolicyConflictException
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.support.AppJson
import kotlinx.serialization.SerializationException

/** Everything the HTTP layer needs, bundled to keep the module signature stable. */
class AppServices(
    val policies: PolicyRepository,
    val decisions: DecisionRepository,
    val reviews: ReviewRepository,
    val decisionService: DecisionService,
    val reviewService: ReviewService,
)

fun Application.module(services: AppServices) {
    val policies = services.policies
    val decisions = services.decisions
    val reviews = services.reviews
    val service = services.decisionService
    val reviewService = services.reviewService
    install(ContentNegotiation) { json(AppJson.instance) }

    install(StatusPages) {
        exception<ApiException> { call, e ->
            call.respond(
                HttpStatusCode.fromValue(e.status),
                ErrorResponse(ErrorBody(e.code, e.message, e.details)),
            )
        }
        exception<PolicyConflictException> { call, e ->
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(ErrorBody("POLICY_CONFLICT", e.message ?: "conflict")),
            )
        }
        exception<SerializationException> { call, e ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorBody("MALFORMED_JSON", "Request body is not valid JSON for this endpoint: ${e.message}")),
            )
        }
        exception<IllegalArgumentException> { call, e ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorBody("BAD_REQUEST", e.message ?: "bad request")),
            )
        }
        exception<Throwable> { call, e ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(ErrorBody("INTERNAL", e.message ?: "internal error")),
            )
        }
    }

    routing {
        get("/health") {
            call.respond(
                mapOf(
                    "status" to "ok",
                    "policyPacks" to policies.list().size.toString(),
                    "decisions" to decisions.count().toString(),
                ),
            )
        }

        route("/policies") {
            get {
                call.respond(policies.list().map { it.toResponse() })
            }
            get("/{packId}") {
                val id = call.parameters["packId"]!!
                val row = policies.list().firstOrNull { it.pack.packId == id }
                    ?: throw ApiException(404, "PACK_NOT_FOUND", "No policy pack with id '$id'")
                call.respond(row.toResponse())
            }
            post("/import") {
                val body = call.receive<PolicyPackImport>()
                val pack = PolicyPackValidator.validate(body)
                when (val result = policies.insert(pack)) {
                    is ImportResult.Created -> call.respond(
                        HttpStatusCode.Created,
                        ImportResponse(pack.packId, "CREATED", result.contentHash),
                    )
                    is ImportResult.Unchanged -> call.respond(
                        HttpStatusCode.OK,
                        ImportResponse(pack.packId, "UNCHANGED", result.contentHash),
                    )
                }
            }
        }

        route("/decisions") {
            post {
                val body = call.receive<DecisionRequest>()
                call.respond(service.decide(body))
            }
            get("/{decisionId}") {
                val id = call.parameters["decisionId"]!!
                val snapshot = decisions.findById(id)
                    ?: throw ApiException(404, "DECISION_NOT_FOUND", "No decision with id '$id'")
                call.respond(snapshot)
            }
            get {
                val applicantId = call.request.queryParameters["applicantId"]
                    ?: throw ApiException(400, "MISSING_PARAM", "query parameter 'applicantId' is required")
                call.respond(decisions.history(applicantId))
            }
        }

        route("/reviews") {
            post {
                val body = call.receive<ReviewRequest>()
                call.respond(reviewService.review(body))
            }
            get("/{reviewId}") {
                val id = call.parameters["reviewId"]!!
                val review = reviews.findById(id)
                    ?: throw ApiException(404, "REVIEW_NOT_FOUND", "No review with id '$id'")
                call.respond(review)
            }
            get {
                val originalId = call.request.queryParameters["originalDecisionId"]
                    ?: throw ApiException(400, "MISSING_PARAM", "query parameter 'originalDecisionId' is required")
                call.respond(reviews.findByOriginal(originalId))
            }
        }
    }
}

private fun PolicyRepository.PackRow.toResponse() = PolicyPackResponse(
    packId = pack.packId,
    level = pack.level.name,
    jurisdiction = pack.jurisdiction,
    effectiveFrom = pack.effectiveFrom,
    effectiveTo = pack.effectiveTo,
    precedence = pack.precedence,
    supersedes = pack.supersedes,
    rules = pack.rules.map {
        RuleImport(
            ruleId = it.ruleId,
            ruleVersion = it.ruleVersion,
            kind = it.kind.name,
            disabilityKinds = it.disabilityKinds.map(DisabilityKind::name),
            thresholdFen = it.thresholdFen,
            certificates = it.certificates.map(CertType::name),
            reasonEligible = it.reasonEligible,
            reasonIneligible = it.reasonIneligible,
        )
    },
    contentHash = contentHash,
    importedAt = importedAt,
)
