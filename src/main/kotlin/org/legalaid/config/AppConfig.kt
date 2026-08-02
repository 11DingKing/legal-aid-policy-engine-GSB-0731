package org.legalaid.config

data class AppConfig(
    val jdbcUrl: String,
    val host: String,
    val port: Int,
    val seedOnStartup: Boolean
) {
    companion object {
        fun fromEnv(): AppConfig {
            val dbPath = System.getenv("LEGAL_AID_DB") ?: "data/legalaid.db"
            val jdbcUrl = "jdbc:sqlite:$dbPath"
            val host = System.getenv("HOST") ?: "0.0.0.0"
            val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
            val seed = System.getenv("SEED_ON_STARTUP")?.toBooleanStrictOrNull() ?: true
            return AppConfig(jdbcUrl, host, port, seed)
        }
    }
}
