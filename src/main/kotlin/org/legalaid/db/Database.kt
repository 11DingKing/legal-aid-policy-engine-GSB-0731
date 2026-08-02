package org.legalaid.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException

class Database private constructor(private val dataSource: HikariDataSource) {

    private val log = LoggerFactory.getLogger(Database::class.java)

    fun <T> transaction(block: (Connection) -> T): T {
        dataSource.connection.use { conn ->
            var previousAutoCommit = true
            try {
                previousAutoCommit = conn.autoCommit
                conn.autoCommit = false
                val result = block(conn)
                conn.commit()
                return result
            } catch (e: SQLException) {
                conn.rollback()
                throw e
            } catch (e: Exception) {
                try { conn.rollback() } catch (_: Exception) {}
                throw e
            } finally {
                try { conn.autoCommit = previousAutoCommit } catch (_: Exception) {}
            }
        }
    }

    fun <T> query(block: (Connection) -> T): T {
        dataSource.connection.use { conn ->
            return block(conn)
        }
    }

    fun migrate() {
        transaction { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """CREATE TABLE IF NOT EXISTS schema_version (
                        version INTEGER PRIMARY KEY,
                        description TEXT NOT NULL,
                        applied_at TEXT NOT NULL DEFAULT (datetime('now'))
                    )"""
                )
            }
            val applied = mutableSetOf<Int>()
            conn.createStatement().executeQuery("SELECT version FROM schema_version").use { rs ->
                while (rs.next()) applied += rs.getInt(1)
            }
            for (m in Schema.MIGRATIONS) {
                if (m.version !in applied) {
                    log.info("Applying migration {}: {}", m.version, m.description)
                    for (stmt in m.statements) {
                        conn.createStatement().use { it.execute(stmt) }
                    }
                    conn.prepareStatement(
                        "INSERT INTO schema_version (version, description) VALUES (?, ?)"
                    ).use { ps ->
                        ps.setInt(1, m.version)
                        ps.setString(2, m.description)
                        ps.executeUpdate()
                    }
                }
            }
        }
    }

    fun close() {
        dataSource.close()
    }

    companion object {
        fun connect(jdbcUrl: String, maxPoolSize: Int = 8): Database {
            val config = HikariConfig().apply {
                this.jdbcUrl = jdbcUrl
                this.driverClassName = "org.sqlite.JDBC"
                this.maximumPoolSize = maxPoolSize
                this.minimumIdle = 1
                this.connectionInitSql = "PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA busy_timeout=10000;"
                this.transactionIsolation = "TRANSACTION_SERIALIZABLE"
                this.poolName = "legal-aid-pool"
            }
            val ds = HikariDataSource(config)
            val db = Database(ds)
            db.migrate()
            return db
        }
    }
}
