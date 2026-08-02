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
import legalaid.seed.SeedData

/**
 * Usage:
 *   ./gradlew run                      -> serve on 8080 (seeds baseline packs if DB empty)
 *   ./gradlew run --args="seed"        -> import ALL corpus packs (incl. round-2) and exit
 *   ./gradlew run --args="seed --all"  -> same as seed
 *   options: --db=<path> --port=<n> (env: LEGAL_AID_DB, PORT)
 */
fun main(args: Array<String>) {
    val options = args.filter { it.startsWith("--") }
        .mapNotNull {
            val idx = it.indexOf('=')
            if (idx > 0) it.substring(2, idx) to it.substring(idx + 1) else it.substring(2) to "true"
        }.toMap()
    val command = args.firstOrNull { !it.startsWith("--") } ?: "serve"

    val dbPath = options["db"] ?: System.getenv("LEGAL_AID_DB") ?: "legalaid.db"
    val port = options["port"]?.toIntOrNull() ?: System.getenv("PORT")?.toIntOrNull() ?: 8080

    val db = Database.file(dbPath)
    db.migrate()

    val policies = PolicyRepository(db)
    val decisions = DecisionRepository(db)
    val reviews = ReviewRepository(db)
    val engine = DecisionEngine(policies::contentHash)
    val service = DecisionService(policies, decisions, engine)
    val reviewService = ReviewService(policies, decisions, reviews, engine)

    fun import(packs: List<legalaid.model.PolicyPack>) {
        packs.forEach { println("imported ${policies.insert(it).pack.packId} (${it.packId})") }
    }

    when (command) {
        "seed" -> {
            import(SeedData.ALL)
            println("Seed complete. ${policies.list().size} packs present in $dbPath")
            db.close()
        }
        "serve" -> {
            if (policies.isEmpty()) {
                println("Empty database: seeding packs ${SeedData.ALL.map { it.packId }}")
                import(SeedData.ALL)
            }
            println("Legal aid policy engine listening on http://localhost:$port (db=$dbPath)")
            embeddedServer(Netty, port = port, host = "0.0.0.0") {
                module(AppServices(policies, decisions, reviews, service, reviewService))
            }.start(wait = true)
        }
        else -> {
            System.err.println("Unknown command '$command'. Use: serve | seed [--all] [--db=path] [--port=n]")
            db.close()
            kotlin.system.exitProcess(2)
        }
    }
}
