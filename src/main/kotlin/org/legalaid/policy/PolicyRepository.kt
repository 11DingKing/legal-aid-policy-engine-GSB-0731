package org.legalaid.policy

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.legalaid.db.Database
import org.legalaid.domain.*
import java.security.MessageDigest

class PolicyImportException(message: String) : RuntimeException(message)

class PolicyRepository(private val db: Database) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun importPack(pack: PolicyPack): PolicyPack {
        validatePack(pack)
        val contentHash = computeContentHash(pack)
        val versioned = pack.copy(
            version = resolveVersion(pack.id),
            contentHash = contentHash,
            importedAt = java.time.Instant.now().toString()
        )

        db.transaction { conn ->
            val existingHash = conn.prepareStatement(
                "SELECT content_hash FROM policy_pack WHERE id = ? ORDER BY version DESC LIMIT 1"
            ).use { ps ->
                ps.setString(1, pack.id)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            if (existingHash == contentHash) {
                return@transaction
            }
            conn.prepareStatement(
                """INSERT INTO policy_pack
                   (id, version, scope, jurisdiction, precedence, effective_from, effective_to, succeeds, imported_at, content_hash)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            ).use { ps ->
                ps.setString(1, versioned.id)
                ps.setInt(2, versioned.version)
                ps.setString(3, versioned.scope.name)
                ps.setString(4, versioned.jurisdiction)
                ps.setInt(5, versioned.precedence)
                ps.setString(6, versioned.effectiveFrom)
                ps.setString(7, versioned.effectiveTo)
                ps.setString(8, versioned.succeeds)
                ps.setString(9, versioned.importedAt)
                ps.setString(10, versioned.contentHash)
                ps.executeUpdate()
            }
            conn.prepareStatement(
                """INSERT INTO rule (id, policy_pack_id, policy_pack_version, rule_type, parameters_json)
                   VALUES (?, ?, ?, ?, ?)"""
            ).use { ps ->
                for (rule in versioned.rules) {
                    ps.setString(1, rule.id)
                    ps.setString(2, versioned.id)
                    ps.setInt(3, versioned.version)
                    ps.setString(4, rule.ruleType.name)
                    ps.setString(5, json.encodeToString(rule.parameters))
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
        return versioned
    }

    private fun resolveVersion(id: String): Int {
        return db.query { conn ->
            conn.prepareStatement(
                "SELECT COALESCE(MAX(version), 0) + 1 FROM policy_pack WHERE id = ?"
            ).use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 1 }
            }
        }
    }

    private fun validatePack(pack: PolicyPack) {
        val errors = mutableListOf<String>()
        if (pack.effectiveTo != null && pack.effectiveTo <= pack.effectiveFrom) {
            errors += "effectiveTo (${pack.effectiveTo}) must be after effectiveFrom (${pack.effectiveFrom})"
        }
        if (pack.scope == PolicyScope.LOCAL) {
            val nationalThreshold = nationalBaselineThreshold()
            val localThreshold = pack.rules
                .firstOrNull { it.ruleType == RuleType.INCOME_THRESHOLD }
                ?.parameters?.thresholdFen
            if (localThreshold != null && nationalThreshold != null && localThreshold < nationalThreshold) {
                errors += "Local threshold $localThreshold fen narrows national baseline $nationalThreshold fen; local packs may only broaden eligibility."
            }
            if (pack.jurisdiction.isNullOrBlank()) {
                errors += "Local packs must declare a jurisdiction."
            }
        }
        if (errors.isNotEmpty()) throw PolicyImportException("Invalid policy pack ${pack.id}: ${errors.joinToString("; ")}")
    }

    fun nationalBaselineThreshold(): Long? {
        return db.query { conn ->
            conn.prepareStatement(
                """SELECT r.parameters_json FROM rule r
                   JOIN policy_pack p ON r.policy_pack_id = p.id AND r.policy_pack_version = p.version
                   WHERE p.scope = 'NATIONAL' AND r.rule_type = 'INCOME_THRESHOLD'
                   ORDER BY p.precedence DESC LIMIT 1"""
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        json.decodeFromString<RuleParameters>(rs.getString(1)).thresholdFen
                    } else null
                }
            }
        }
    }

    fun activePacksAt(date: String, jurisdiction: String): List<PolicyPack> {
        val packs = mutableListOf<PolicyPack>()
        db.query { conn ->
            conn.prepareStatement(
                """SELECT id, version, scope, jurisdiction, precedence, effective_from, effective_to, succeeds, imported_at, content_hash
                   FROM policy_pack
                   WHERE effective_from <= ? AND (effective_to IS NULL OR effective_to > ?)
                   ORDER BY precedence DESC"""
            ).use { ps ->
                ps.setString(1, date)
                ps.setString(2, date)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val packId = rs.getString("id")
                        val version = rs.getInt("version")
                        val scope = PolicyScope.valueOf(rs.getString("scope"))
                        val packJurisdiction = rs.getString("jurisdiction")
                        if (scope == PolicyScope.LOCAL && packJurisdiction != jurisdiction) continue

                        val rules = conn.prepareStatement(
                            """SELECT id, rule_type, parameters_json FROM rule
                               WHERE policy_pack_id = ? AND policy_pack_version = ?"""
                        ).use { rps ->
                            rps.setString(1, packId)
                            rps.setInt(2, version)
                            rps.executeQuery().use { rrs ->
                                val list = mutableListOf<RuleDef>()
                                while (rrs.next()) {
                                    list += RuleDef(
                                        id = rrs.getString("id"),
                                        ruleType = RuleType.valueOf(rrs.getString("rule_type")),
                                        parameters = json.decodeFromString<RuleParameters>(rrs.getString("parameters_json"))
                                    )
                                }
                                list
                            }
                        }
                        packs += PolicyPack(
                            id = packId,
                            version = version,
                            scope = scope,
                            jurisdiction = packJurisdiction,
                            precedence = rs.getInt("precedence"),
                            effectiveFrom = rs.getString("effective_from"),
                            effectiveTo = rs.getString("effective_to"),
                            succeeds = rs.getString("succeeds"),
                            rules = rules,
                            importedAt = rs.getString("imported_at"),
                            contentHash = rs.getString("content_hash")
                        )
                    }
                }
            }
        }
        return packs
    }

    fun hasAnyPacks(): Boolean {
        return db.query { conn ->
            conn.createStatement().executeQuery("SELECT COUNT(*) FROM policy_pack").use { rs ->
                rs.next() && rs.getInt(1) > 0
            }
        }
    }

    fun allPacks(): List<PolicyPack> {
        return db.query { conn ->
            val list = mutableListOf<PolicyPack>()
            conn.createStatement().executeQuery(
                """SELECT id, version, scope, jurisdiction, precedence, effective_from, effective_to, succeeds, imported_at, content_hash
                   FROM policy_pack ORDER BY precedence DESC, version DESC"""
            ).use { rs ->
                while (rs.next()) {
                    val packId = rs.getString("id")
                    val version = rs.getInt("version")
                    val rules = conn.prepareStatement(
                        "SELECT id, rule_type, parameters_json FROM rule WHERE policy_pack_id = ? AND policy_pack_version = ?"
                    ).use { rps ->
                        rps.setString(1, packId)
                        rps.setInt(2, version)
                        rps.executeQuery().use { rrs ->
                            val rlist = mutableListOf<RuleDef>()
                            while (rrs.next()) {
                                rlist += RuleDef(
                                    id = rrs.getString("id"),
                                    ruleType = RuleType.valueOf(rrs.getString("rule_type")),
                                    parameters = json.decodeFromString<RuleParameters>(rrs.getString("parameters_json"))
                                )
                            }
                            rlist
                        }
                    }
                    list += PolicyPack(
                        id = packId, version = version,
                        scope = PolicyScope.valueOf(rs.getString("scope")),
                        jurisdiction = rs.getString("jurisdiction"),
                        precedence = rs.getInt("precedence"),
                        effectiveFrom = rs.getString("effective_from"),
                        effectiveTo = rs.getString("effective_to"),
                        succeeds = rs.getString("succeeds"),
                        rules = rules,
                        importedAt = rs.getString("imported_at"),
                        contentHash = rs.getString("content_hash")
                    )
                }
            }
            list
        }
    }

    private fun computeContentHash(pack: PolicyPack): String {
        val canonical = buildString {
            append(pack.id).append('|')
            append(pack.scope).append('|')
            append(pack.jurisdiction).append('|')
            append(pack.precedence).append('|')
            append(pack.effectiveFrom).append('|')
            append(pack.effectiveTo).append('|')
            append(pack.succeeds).append('|')
            pack.rules.sortedBy { it.id }.forEach { r ->
                append(r.id).append(':').append(r.ruleType).append(':')
                append(json.encodeToString(r.parameters)).append(';')
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
