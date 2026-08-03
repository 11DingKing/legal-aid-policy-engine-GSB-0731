package org.legalaid

import org.legalaid.db.Database
import org.legalaid.engine.DecisionEngine
import org.legalaid.engine.DecisionService
import org.legalaid.policy.PolicyRepository
import org.legalaid.policy.Seed
import org.legalaid.review.ReviewService
import org.legalaid.review.ReviewStore
import org.legalaid.snapshot.SnapshotStore
import java.io.File
import java.nio.file.Files

data class TestEnv(
    val db: Database,
    val policyRepo: PolicyRepository,
    val engine: DecisionEngine,
    val snapshots: SnapshotStore,
    val service: DecisionService,
    val reviewStore: ReviewStore,
    val reviewService: ReviewService,
    val dbFile: File
) {
    fun close() {
        db.close()
        dbFile.delete()
        File(dbFile.parent).deleteRecursively()
    }
}

fun newTestEnv(seed: Boolean = true): TestEnv {
    val dir = Files.createTempDirectory("legalaid-test").toFile()
    val dbFile = File(dir, "test.db")
    val db = Database.connect("jdbc:sqlite:${dbFile.absolutePath}", maxPoolSize = 8)
    val repo = PolicyRepository(db)
    if (seed) Seed.allSeedPacks().forEach { repo.importPack(it) }
    val engine = DecisionEngine(repo)
    val snapshots = SnapshotStore(db)
    val service = DecisionService(engine, snapshots)
    val reviewStore = ReviewStore(db)
    val reviewService = ReviewService(engine, snapshots, reviewStore, repo)
    return TestEnv(db, repo, engine, snapshots, service, reviewStore, reviewService, dbFile)
}
