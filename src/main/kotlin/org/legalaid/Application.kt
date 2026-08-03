package org.legalaid

import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.routing.*
import org.legalaid.api.configureSerialization
import org.legalaid.api.configureStatusPages
import org.legalaid.api.decisionRoutes
import org.legalaid.api.healthRoutes
import org.legalaid.api.policyRoutes
import org.legalaid.api.reviewRoutes
import org.legalaid.config.AppConfig
import org.legalaid.db.Database
import org.legalaid.engine.DecisionEngine
import org.legalaid.engine.DecisionService
import org.legalaid.policy.PolicyRepository
import org.legalaid.policy.Seed
import org.legalaid.review.ReviewService
import org.legalaid.review.ReviewStore
import org.legalaid.snapshot.SnapshotStore
import org.slf4j.LoggerFactory
import java.io.File

fun main() {
    val config = AppConfig.fromEnv()
    val dbFile = File(config.jdbcUrl.removePrefix("jdbc:sqlite:"))
    dbFile.parentFile?.mkdirs()

    val log = LoggerFactory.getLogger("Application")
    val db = Database.connect(config.jdbcUrl)
    val policyRepo = PolicyRepository(db)

    if (config.seedOnStartup) {
        Seed.seedIfEmpty(policyRepo)
        log.info("Seed policy packs ensured (count={})", policyRepo.allPacks().size)
    }

    val engine = DecisionEngine(policyRepo)
    val snapshots = SnapshotStore(db)
    val service = DecisionService(engine, snapshots)
    val reviewStore = ReviewStore(db)
    val reviewService = ReviewService(engine, snapshots, reviewStore, policyRepo)

    embeddedServer(Netty, port = config.port, host = config.host) {
        configureSerialization()
        configureStatusPages()
        routing {
            healthRoutes(db, policyRepo)
            decisionRoutes(service, snapshots)
            policyRoutes(policyRepo)
            reviewRoutes(reviewService, reviewStore)
        }
    }.start(wait = true)
}
