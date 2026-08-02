package legalaid.db

import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant

/**
 * Thin SQLite wrapper holding a single JDBC connection. SQLite only allows one writer at a
 * time, so every repository serializes its work on [lock]; this makes concurrent imports,
 * decisions and reviews safe and deterministic (the UNIQUE constraints resolve races).
 *
 * Schema is set up by replaying idempotent migrations recorded in `schema_migrations`, so the
 * database is repeatable: booting against an empty file or an already-migrated file both work.
 */
class Database(val url: String) {
    val lock = Any()
    val connection: Connection = DriverManager.getConnection(url).apply {
        autoCommit = true
        createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
        createStatement().use { it.execute("PRAGMA busy_timeout = 5000") }
    }

    fun migrate() = synchronized(lock) {
        execute(
            "CREATE TABLE IF NOT EXISTS schema_migrations (version INTEGER PRIMARY KEY, applied_at TEXT NOT NULL)"
        )
        for ((version, resource) in MIGRATIONS) {
            if (migrationApplied(version)) continue
            val sql = requireNotNull(this::class.java.getResourceAsStream(resource)) {
                "missing migration resource $resource"
            }.bufferedReader().use { it.readText() }
            connection.createStatement().use { st ->
                sql.split(";")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { st.execute(it) }
            }
            connection.prepareStatement(
                "INSERT INTO schema_migrations(version, applied_at) VALUES (?, ?)"
            ).use { ps ->
                ps.setInt(1, version)
                ps.setString(2, Instant.now().toString())
                ps.executeUpdate()
            }
        }
    }

    private fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    private fun migrationApplied(version: Int): Boolean {
        connection.prepareStatement("SELECT 1 FROM schema_migrations WHERE version = ?").use { ps ->
            ps.setInt(1, version)
            ps.executeQuery().use { rs -> return rs.next() }
        }
    }

    fun close() = connection.close()

    companion object {
        private val MIGRATIONS: List<Pair<Int, String>> = listOf(
            1 to "/db/migration/V1__init.sql",
            2 to "/db/migration/V2__reviews.sql",
        )
    }
}
