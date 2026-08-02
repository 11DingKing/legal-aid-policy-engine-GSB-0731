package legalaid.db

import java.sql.Connection
import java.sql.DriverManager

/**
 * Single-connection SQLite database. All access is funneled through [lock] so the
 * service is safe under concurrent HTTP requests (SQLite allows only one writer anyway).
 */
class Database(val url: String) {

    val lock = Any()

    val connection: Connection = DriverManager.getConnection(url).apply {
        autoCommit = true
    }

    fun migrate() = synchronized(lock) {
        execute("PRAGMA journal_mode=WAL")
        execute("PRAGMA foreign_keys=ON")
        execute("CREATE TABLE IF NOT EXISTS schema_migrations (version INTEGER PRIMARY KEY, applied_at TEXT NOT NULL)")
        for ((version, resource) in MIGRATIONS) {
            if (migrationApplied(version)) continue
            // strip '--' comment lines before splitting so comment text can never break statements
            val sql = Database::class.java.getResource("/db/migration/$resource")!!.readText()
                .lines()
                .filterNot { it.trimStart().startsWith("--") }
                .joinToString("\n")
            for (statement in sql.split(";").map { it.trim() }.filter { it.isNotEmpty() }) {
                execute(statement)
            }
            execute("INSERT INTO schema_migrations(version, applied_at) VALUES ($version, datetime('now'))")
        }
    }

    private fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    private fun migrationApplied(version: Int): Boolean {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM schema_migrations WHERE version = $version").use { rs ->
                return rs.next() && rs.getInt(1) > 0
            }
        }
    }

    fun close() = connection.close()

    companion object {
        /** Repeatable, ordered migration files under resources/db/migration. */
        private val MIGRATIONS = listOf(1 to "V1__init.sql", 2 to "V2__reviews.sql")

        fun file(path: String) = Database("jdbc:sqlite:$path")
    }
}
