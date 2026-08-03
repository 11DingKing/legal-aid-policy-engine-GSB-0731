package org.legalaid.api

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.Json
import org.legalaid.domain.*
import org.legalaid.engine.DecisionService
import org.legalaid.engine.NoApplicablePolicyException
import org.legalaid.policy.PolicyConflictException
import org.legalaid.policy.PolicyImportException
import org.legalaid.policy.PolicyRepository
import org.legalaid.review.OriginalSnapshotNotFoundException
import org.legalaid.review.ReviewService
import org.legalaid.snapshot.SnapshotStore
import org.legalaid.validation.ValidationException

fun Application.configureSerialization() {
    install(ContentNegotiation) {
        json(Json {
            prettyPrint = true
            encodeDefaults = true
            ignoreUnknownKeys = true
        })
    }
}

fun Application.configureStatusPages() {
    install(StatusPages) {
        exception<ValidationException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("Validation failed", cause.errors.map { it.message })
            )
        }
        exception<NoApplicablePolicyException> { call, cause ->
            call.respond(
                HttpStatusCode.UnprocessableEntity,
                ErrorResponse(cause.message!!)
            )
        }
        exception<PolicyImportException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(cause.message!!)
            )
        }
        exception<PolicyConflictException> { call, cause ->
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(cause.message!!)
            )
        }
        exception<OriginalSnapshotNotFoundException> { call, cause ->
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(cause.message!!)
            )
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(cause.message ?: "Invalid argument")
            )
        }
    }
}

fun Route.healthRoutes(db: org.legalaid.db.Database, policyRepo: PolicyRepository) {
    get("/health") {
        val dbOk = try {
            db.query { it.createStatement().executeQuery("SELECT 1").next() }
            "UP"
        } catch (e: Exception) {
            "DOWN: ${e.message}"
        }
        call.respond(HealthResponse("UP", dbOk, policyRepo.hasAnyPacks()))
    }
}

fun Route.decisionRoutes(service: DecisionService, snapshots: SnapshotStore) {
    route("/api/v1/decisions") {
        post {
            val req = call.receive<DecisionRequest>()
            val snapshot = service.decide(req.toFacts(), req.decisionDate)
            call.respond(HttpStatusCode.OK, snapshot)
        }
        get("/{snapshotId}") {
            val id = call.parameters["snapshotId"]!!
            val snapshot = snapshots.getById(id)
                ?: return@get call.respond(HttpStatusCode.NotFound, ErrorResponse("Snapshot not found: $id"))
            call.respond(snapshot)
        }
    }
    get("/api/v1/applications/{applicationId}/decisions") {
        val appId = call.parameters["applicationId"]!!
        call.respond(snapshots.listByApplication(appId))
    }
}

fun Route.policyRoutes(policyRepo: PolicyRepository) {
    route("/api/v1/policies") {
        get {
            call.respond(policyRepo.allPacks().map { it.toDto() })
        }
        post("/import") {
            val req = call.receive<ImportPolicyRequest>()
            val pack = req.toDomain()
            val imported = policyRepo.importPack(pack)
            call.respond(
                HttpStatusCode.Created,
                ImportPolicyResponse(
                    id = imported.id,
                    version = imported.version,
                    contentHash = imported.contentHash,
                    importedAt = imported.importedAt,
                    rules = imported.rules.map { it.toDto() }
                )
            )
        }
    }
}

private fun PolicyPack.toDto(): PolicyPackDto = PolicyPackDto(
    id = id,
    version = version,
    scope = scope.name,
    jurisdiction = jurisdiction,
    precedence = precedence,
    effectiveFrom = effectiveFrom,
    effectiveTo = effectiveTo,
    succeeds = succeeds,
    rules = rules.map { it.toDto() },
    importedAt = importedAt,
    contentHash = contentHash
)

private fun RuleDef.toDto(): RuleDefDto {
    val params = buildMap {
        parameters.thresholdFen?.let { put("thresholdFen", it.toString()) }
        parameters.coveredDisabilityKinds?.let { put("coveredDisabilityKinds", it.joinToString(",")) }
        parameters.coveredCaseTypes?.let { put("coveredCaseTypes", it.joinToString(",")) }
        parameters.certificateType?.let { put("certificateType", it) }
    }
    return RuleDefDto(id = id, ruleType = ruleType.name, parameters = params)
}

private fun ImportPolicyRequest.toDomain(): PolicyPack {
    val scope = PolicyScope.entries.firstOrNull { it.name.equals(scope, ignoreCase = true) }
        ?: throw IllegalArgumentException("Unknown scope: $scope")
    val rules = rules.map { r ->
        val ruleType = RuleType.entries.firstOrNull { it.name.equals(r.ruleType, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown ruleType: ${r.ruleType}")
        val kinds = r.coveredDisabilityKinds?.map { k ->
            DisabilityKind.fromString(k)
                ?: throw IllegalArgumentException("Unknown disability kind: $k")
        }
        val cases = r.coveredCaseTypes?.map { c ->
            CaseType.fromString(c)
                ?: throw IllegalArgumentException("Unknown case type: $c")
        }
        RuleDef(
            id = r.id,
            ruleType = ruleType,
            parameters = RuleParameters(
                thresholdFen = r.thresholdFen,
                coveredDisabilityKinds = kinds,
                coveredCaseTypes = cases,
                certificateType = r.certificateType
            )
        )
    }
    return PolicyPack(
        id = id,
        version = version,
        scope = scope,
        jurisdiction = jurisdiction,
        precedence = precedence,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        succeeds = succeeds,
        rules = rules,
        importedAt = "",
        contentHash = ""
    )
}

fun Route.reviewRoutes(reviewService: ReviewService, reviewStore: org.legalaid.review.ReviewStore) {
    route("/api/v1/reviews") {
        post {
            val req = call.receive<ReviewRequest>()
            val result = reviewService.review(req)
            call.respond(HttpStatusCode.OK, result)
        }
        get("/{reviewId}") {
            val id = call.parameters["reviewId"]!!
            val result = reviewStore.getById(id)
                ?: return@get call.respond(HttpStatusCode.NotFound, ErrorResponse("Review not found: $id"))
            call.respond(result)
        }
    }
    get("/api/v1/applications/{applicationId}/reviews") {
        val appId = call.parameters["applicationId"]!!
        call.respond(reviewStore.listByApplication(appId))
    }
}
