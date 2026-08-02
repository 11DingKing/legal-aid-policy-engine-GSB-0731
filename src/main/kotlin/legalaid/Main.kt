package legalaid

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import legalaid.api.AppServices
import legalaid.api.module
import legalaid.db.Database
import legalaid.db.DecisionRepository
import legalaid.db.PolicyRepository
import legalaid.db.ReviewRepository
import legalaid.engine.DecisionEngine
import legalaid.engine.DecisionService
import legalaid.engine.ReviewService
import legalaid.model.PolicyPack
import legalaid.seed.SeedData

/**
 * Entry point. Usage:
 *   run                       -> migrate, seed the baseline corpus, then serve.
 *   run --serve               -> migrate and serve (no seeding).
 *   run --seed                -> migrate and seed only, then exit.
 *
 * DB path comes from `--db=<path>` or the LEGAL_AID_DB env var (default `legalaid.db`).
 * Port comes from `--port=<n>` or the PORT env var (default 8080).
 */
fun main(args: Array<String>) {
    val opts = args.filter { it.startsWith("--") }.associate {
        val body = it.removePrefix("--")
        val eq = body.indexOf('=')
        if (eq < 0) body to "true" else body.substring(0, eq) to body.substring(eq + 1)
    }
    val flags = args.filter { !it.startsWith("--") }.toSet()

    val dbPath = opts["db"] ?: System.getenv("LEGAL_AID_DB") ?: "legalaid.db"
    val port = (opts["port"] ?: System.getenv("PORT"))?.toIntOrNull() ?: 8080

    val database = Database("jdbc:sqlite:$dbPath")
    database.migrate()

    val policies = PolicyRepository(database)
    val decisions = DecisionRepository(database)
    val reviews = ReviewRepository(database)
    val engine = DecisionEngine { policies.contentHash(it) }
    val decisionService = DecisionService(policies, decisions, engine)
    val reviewService = ReviewService(policies, decisions, reviews, engine)

    fun importAll(repo: PolicyRepository, packs: List<PolicyPack>) {
        packs.forEach { repo.insert(it) }
    }

    val seedOnly = "--seed" in flags || opts["seed"] == "true"
    val serveOnly = "--serve" in flags || opts["serve"] == "true"

    // The seeded corpus is the full round-2 set: national + both River City income packs plus the
    // same-day narrowing clause. Imports are immutable and idempotent, so seeding is safe to repeat.
    val corpus = SeedData.ALL

    when {
        seedOnly -> {
            importAll(policies, corpus)
            println("Seeded ${corpus.size} packs into $dbPath")
        }
        else -> {
            // Default `run`: seed the corpus once (idempotent), then serve.
            if (!serveOnly && policies.isEmpty()) {
                importAll(policies, corpus)
                println("Seeded ${corpus.size} packs into $dbPath")
            }
            val services = AppServices(policies, decisions, reviews, decisionService, reviewService)
            println("Starting legal-aid policy engine on http://0.0.0.0:$port (db=$dbPath)")
            embeddedServer(Netty, port = port, host = "0.0.0.0") {
                module(services)
            }.start(wait = true)
        }
    }
}
