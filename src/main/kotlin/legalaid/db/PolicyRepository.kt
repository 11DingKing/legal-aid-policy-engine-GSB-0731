package legalaid.db

import legalaid.model.PolicyPack
import legalaid.support.AppJson
import legalaid.support.Hashing
import java.time.Instant

/** Raised when importing a pack whose packId already exists with different content. */
class PolicyConflictException(val packId: String) :
    RuntimeException("Policy pack '$packId' already exists with different content; packs are immutable")

sealed interface ImportResult {
    val pack: PolicyPack
    val contentHash: String

    /** Newly inserted pack. */
    data class Created(override val pack: PolicyPack, override val contentHash: String) : ImportResult

    /** Identical content was already present; nothing changed. */
    data class Unchanged(override val pack: PolicyPack, override val contentHash: String) : ImportResult
}

class PolicyRepository(private val db: Database) {

    fun contentHash(pack: PolicyPack): String =
        Hashing.sha256(AppJson.instance.encodeToString(PolicyPack.serializer(), pack))

    fun insert(pack: PolicyPack): ImportResult = synchronized(db.lock) {
        val hash = contentHash(pack)
        val existing = find(pack.packId)
        if (existing != null) {
            val existingHash = contentHash(existing.first)
            if (existingHash == hash) return ImportResult.Unchanged(pack, hash)
            throw PolicyConflictException(pack.packId)
        }
        db.connection.prepareStatement(
            "INSERT INTO policy_packs(pack_id, level, jurisdiction, effective_from, effective_to, " +
                "precedence, supersedes, content_json, content_hash, imported_at) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?)"
        ).use { ps ->
            ps.setString(1, pack.packId)
            ps.setString(2, pack.level.name)
            ps.setString(3, pack.jurisdiction)
            ps.setString(4, pack.effectiveFrom)
            ps.setString(5, pack.effectiveTo)
            ps.setInt(6, pack.precedence)
            ps.setString(7, pack.supersedes)
            ps.setString(8, AppJson.instance.encodeToString(PolicyPack.serializer(), pack))
            ps.setString(9, hash)
            ps.setString(10, Instant.now().toString())
            ps.executeUpdate()
        }
        ImportResult.Created(pack, hash)
    }

    /** Returns (pack, importedAt). */
    fun find(packId: String): Pair<PolicyPack, String>? = synchronized(db.lock) {
        db.connection.prepareStatement(
            "SELECT content_json, imported_at FROM policy_packs WHERE pack_id = ?"
        ).use { ps ->
            ps.setString(1, packId)
            val rs = ps.executeQuery()
            if (!rs.next()) return null
            AppJson.instance.decodeFromString(PolicyPack.serializer(), rs.getString(1)) to rs.getString(2)
        }
    }

    data class PackRow(val pack: PolicyPack, val contentHash: String, val importedAt: String)

    fun list(): List<PackRow> = synchronized(db.lock) {
        db.connection.createStatement().use { st ->
            val rs = st.executeQuery(
                "SELECT content_json, content_hash, imported_at FROM policy_packs ORDER BY pack_id"
            )
            val out = mutableListOf<PackRow>()
            while (rs.next()) {
                out += PackRow(
                    AppJson.instance.decodeFromString(PolicyPack.serializer(), rs.getString(1)),
                    rs.getString(2),
                    rs.getString(3),
                )
            }
            out
        }
    }

    fun isEmpty(): Boolean = synchronized(db.lock) {
        db.connection.createStatement().use { st ->
            val rs = st.executeQuery("SELECT COUNT(*) FROM policy_packs")
            rs.next() && rs.getInt(1) == 0
        }
    }
}
