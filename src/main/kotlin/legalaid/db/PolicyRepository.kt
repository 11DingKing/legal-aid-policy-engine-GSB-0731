package legalaid.db

import legalaid.api.ApiException
import legalaid.model.PolicyPack
import legalaid.support.AppJson
import legalaid.support.Hashing
import kotlinx.serialization.encodeToString
import java.time.Instant

/** Result of importing a pack: either freshly [Created] or a byte-identical [Unchanged] no-op. */
sealed interface ImportResult {
    val pack: PolicyPack
    val contentHash: String

    data class Created(override val pack: PolicyPack, override val contentHash: String) : ImportResult
    data class Unchanged(override val pack: PolicyPack, override val contentHash: String) : ImportResult
}

class PolicyRepository(private val db: Database) {

    /** Canonical content hash of a pack, independent of import metadata. */
    fun contentHash(pack: PolicyPack): String =
        Hashing.sha256(AppJson.instance.encodeToString(pack))

    /**
     * Import is immutable and idempotent:
     * - unknown pack_id -> insert and report [ImportResult.Created];
     * - existing pack_id with identical content hash -> [ImportResult.Unchanged] no-op;
     * - existing pack_id with a diverging hash -> 409 conflict so old snapshots never drift.
     *
     * Concurrency: the whole read-then-write is serialized on the DB lock, and the PRIMARY KEY
     * on pack_id means at most one writer can create a given pack_id.
     */
    fun insert(pack: PolicyPack): ImportResult = synchronized(db.lock) {
        val hash = contentHash(pack)
        val existing = findRaw(pack.packId)
        if (existing != null) {
            return if (existing.second == hash) {
                ImportResult.Unchanged(existing.first, hash)
            } else {
                throw ApiException(
                    status = 409,
                    code = "PACK_CONFLICT",
                    message = "pack ${pack.packId} already imported with different content",
                )
            }
        }
        val json = AppJson.instance.encodeToString(pack)
        db.connection.prepareStatement(
            """
            INSERT INTO policy_packs
                (pack_id, level, jurisdiction, effective_from, effective_to,
                 precedence, supersedes, content_json, content_hash, imported_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, pack.packId)
            ps.setString(2, pack.level.name)
            ps.setString(3, pack.jurisdiction)
            ps.setString(4, pack.effectiveFrom)
            ps.setString(5, pack.effectiveTo)
            ps.setInt(6, pack.precedence)
            ps.setString(7, pack.supersedes)
            ps.setString(8, json)
            ps.setString(9, hash)
            ps.setString(10, Instant.now().toString())
            ps.executeUpdate()
        }
        ImportResult.Created(pack, hash)
    }

    private fun findRaw(packId: String): Pair<PolicyPack, String>? {
        db.connection.prepareStatement(
            "SELECT content_json, content_hash FROM policy_packs WHERE pack_id = ?"
        ).use { ps ->
            ps.setString(1, packId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                val pack = AppJson.instance.decodeFromString<PolicyPack>(rs.getString("content_json"))
                return pack to rs.getString("content_hash")
            }
        }
    }

    fun find(packId: String): Pair<PolicyPack, String>? = synchronized(db.lock) { findRaw(packId) }

    /** All packs, deterministically ordered so listings are reproducible. */
    fun list(): List<PackRow> = synchronized(db.lock) {
        val rows = mutableListOf<PackRow>()
        db.connection.prepareStatement(
            "SELECT content_json, content_hash, imported_at FROM policy_packs " +
                "ORDER BY effective_from, precedence, pack_id"
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows += PackRow(
                        pack = AppJson.instance.decodeFromString(rs.getString("content_json")),
                        contentHash = rs.getString("content_hash"),
                        importedAt = rs.getString("imported_at"),
                    )
                }
            }
        }
        rows
    }

    fun isEmpty(): Boolean = synchronized(db.lock) {
        db.connection.prepareStatement("SELECT 1 FROM policy_packs LIMIT 1").use { ps ->
            ps.executeQuery().use { rs -> !rs.next() }
        }
    }

    data class PackRow(val pack: PolicyPack, val contentHash: String, val importedAt: String)
}
