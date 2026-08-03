package org.legalaid.policy

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.legalaid.db.Database
import org.legalaid.domain.*
import java.security.MessageDigest
import java.sql.SQLException

class PolicyImportException(message: String) : RuntimeException(message)

class PolicyConflictException(
    val packId: String,
    val requestedVersion: Int,
    message: String
) : RuntimeException(message)

class PolicyRepository(private val db: Database) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun importPack(pack: PolicyPack): PolicyPack {
        validatePack(pack)
        var lastError: Exception? = null
        repeat(MAX_BUSY_RETRIES) { attempt ->
            try {
                return importPackOnce(pack)
            } catch (e: RetryableImportException) {
                lastError = e
                Thread.sleep(BUSY_BACKOFF_MS * (attempt + 1))
            } catch (e: SQLException) {
                if (isBusyError(e)) {
                    lastError = e
                    Thread.sleep(BUSY_BACKOFF_MS * (attempt + 1))
                } else {
                    throw e
                }
            }
        }
        throw lastError ?: SQLException("Import failed after retries")
    }

    private fun importPackOnce(pack: PolicyPack): PolicyPack {
        val contentHash = computeContentHash(pack)
        val importedAt = java.time.Instant.now().toString()
        var attemptedVersion = if (pack.version > 0) pack.version else 0

        return try {
            db.transaction { conn ->
                val existingByIdAndHash = conn.prepareStatement(
                    "SELECT version FROM policy_pack WHERE id = ? AND content_hash = ? ORDER BY version DESC LIMIT 1"
                ).use { ps ->
                    ps.setString(1, pack.id)
                    ps.setString(2, contentHash)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else null }
                }
                if (existingByIdAndHash != null) {
                    return@transaction loadPack(conn, pack.id, existingByIdAndHash)
                }

                val requestedVersion = if (pack.version > 0) pack.version else {
                    conn.prepareStatement(
                        "SELECT COALESCE(MAX(version), 0) + 1 FROM policy_pack WHERE id = ?"
                    ).use { ps ->
                        ps.setString(1, pack.id)
                        ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 1 }
                    }
                }
                attemptedVersion = requestedVersion

                val occupantHash = conn.prepareStatement(
                    "SELECT content_hash FROM policy_pack WHERE id = ? AND version = ?"
                ).use { ps ->
                    ps.setString(1, pack.id)
                    ps.setInt(2, requestedVersion)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
                if (occupantHash != null && occupantHash != contentHash) {
                    if (pack.version <= 0) {
                        throw RetryableImportException()
                    }
                    throw PolicyConflictException(
                        pack.id, requestedVersion,
                        "Policy pack ${pack.id} version $requestedVersion already exists with a different content hash; " +
                            "a version number is immutable once imported."
                    )
                }

                val versioned = pack.copy(
                    version = requestedVersion,
                    contentHash = contentHash,
                    importedAt = importedAt
                )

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
                versioned
            }
        } catch (e: SQLException) {
            if (!isUniqueViolation(e)) throw e
            val occupant = occupantOf(pack.id, attemptedVersion)
            when {
                occupant == null && pack.version <= 0 -> throw RetryableImportException()
                occupant == contentHash -> loadPackByIdentifier(pack.id, attemptedVersion)
                pack.version <= 0 -> throw RetryableImportException()
                else -> throw PolicyConflictException(
                    pack.id, attemptedVersion,
                    "Concurrent import conflict for policy pack ${pack.id} version $attemptedVersion: a different " +
                        "content hash was committed concurrently. Only one content hash may become the valid version."
                )
            }
        }
    }

    private class RetryableImportException : SQLException("retryable version race")

    private fun occupantOf(id: String, version: Int): String? {
        if (version <= 0) return null
        return db.query { conn ->
            conn.prepareStatement(
                "SELECT content_hash FROM policy_pack WHERE id = ? AND version = ?"
            ).use { ps ->
                ps.setString(1, id)
                ps.setInt(2, version)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }
    }

    private fun loadPackByIdentifier(id: String, version: Int): PolicyPack {
        return db.query { conn -> loadPack(conn, id, version) }
    }

    private fun isUniqueViolation(e: SQLException): Boolean {
        val msg = e.message ?: return false
        return msg.contains("UNIQUE constraint failed", ignoreCase = true) ||
            msg.contains("PRIMARY KEY must be unique", ignoreCase = true) ||
            msg.contains("constraint failed", ignoreCase = true)
    }

    private fun isBusyError(e: SQLException): Boolean {
        val msg = e.message ?: return false
        return msg.contains("SQLITE_BUSY", ignoreCase = true) ||
            msg.contains("database is locked", ignoreCase = true) ||
            msg.contains("database table is locked", ignoreCase = true)
    }

    companion object {
        private const val MAX_BUSY_RETRIES = 10
        private const val BUSY_BACKOFF_MS = 20L
    }

    private data class PackRow(
        val id: String,
        val version: Int,
        val scope: PolicyScope,
        val jurisdiction: String?,
        val precedence: Int,
        val effectiveFrom: String,
        val effectiveTo: String?,
        val succeeds: String?,
        val importedAt: String,
        val contentHash: String
    )

    private fun loadPack(conn: java.sql.Connection, id: String, version: Int): PolicyPack {
        val packRow = conn.prepareStatement(
            """SELECT id, version, scope, jurisdiction, precedence, effective_from, effective_to, succeeds, imported_at, content_hash
               FROM policy_pack WHERE id = ? AND version = ?"""
        ).use { ps ->
            ps.setString(1, id)
            ps.setInt(2, version)
            ps.executeQuery().use { rs ->
                if (!rs.next()) throw IllegalStateException("Pack $id v$version vanished during load")
                PackRow(
                    id = rs.getString("id"),
                    version = rs.getInt("version"),
                    scope = PolicyScope.valueOf(rs.getString("scope")),
                    jurisdiction = rs.getString("jurisdiction"),
                    precedence = rs.getInt("precedence"),
                    effectiveFrom = rs.getString("effective_from"),
                    effectiveTo = rs.getString("effective_to"),
                    succeeds = rs.getString("succeeds"),
                    importedAt = rs.getString("imported_at"),
                    contentHash = rs.getString("content_hash")
                )
            }
        }
        val rules = conn.prepareStatement(
            "SELECT id, rule_type, parameters_json FROM rule WHERE policy_pack_id = ? AND policy_pack_version = ?"
        ).use { rps ->
            rps.setString(1, id)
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
        return PolicyPack(
            id = packRow.id,
            version = packRow.version,
            scope = packRow.scope,
            jurisdiction = packRow.jurisdiction,
            precedence = packRow.precedence,
            effectiveFrom = packRow.effectiveFrom,
            effectiveTo = packRow.effectiveTo,
            succeeds = packRow.succeeds,
            rules = rules,
            importedAt = packRow.importedAt,
            contentHash = packRow.contentHash
        )
    }

    private fun validatePack(pack: PolicyPack) {
        val errors = mutableListOf<String>()
        if (pack.effectiveTo != null && pack.effectiveTo <= pack.effectiveFrom) {
            errors += "effectiveTo (${pack.effectiveTo}) must be after effectiveFrom (${pack.effectiveFrom})"
        }
        if (pack.rules.isEmpty()) {
            errors += "Policy pack must contain at least one rule."
        }

        val ruleIds = pack.rules.map { it.id }
        val duplicateRuleIds = ruleIds.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
        if (duplicateRuleIds.isNotEmpty()) {
            errors += "Duplicate rule ids within pack: ${duplicateRuleIds.joinToString()}"
        }

        val certTypes = pack.rules.filter { it.ruleType == RuleType.LOW_INCOME_CERTIFICATE }
            .mapNotNull { it.parameters.certificateType }
        val duplicateCerts = certTypes.groupingBy { it }.eachCount().filter { it.value > 1 }.keys
        if (duplicateCerts.isNotEmpty()) {
            errors += "Duplicate low-income certificate rules within pack: ${duplicateCerts.joinToString()}"
        }

        if (pack.scope == PolicyScope.LOCAL) {
            if (pack.jurisdiction.isNullOrBlank()) {
                errors += "Local packs must declare a jurisdiction."
            }

            val nationalThreshold = nationalBaselineThreshold()
            val localThreshold = pack.rules
                .firstOrNull { it.ruleType == RuleType.INCOME_THRESHOLD }
                ?.parameters?.thresholdFen
            if (localThreshold != null && nationalThreshold != null && localThreshold < nationalThreshold) {
                errors += "Local threshold $localThreshold fen narrows national baseline $nationalThreshold fen; local packs may only broaden eligibility."
            }

            val nationalCriminal = nationalCriminalNoticeCoverage()
            val localCriminal = pack.rules
                .firstOrNull { it.ruleType == RuleType.CRIMINAL_NOTICE }
            if (localCriminal != null && nationalCriminal != null) {
                val localKinds = localCriminal.parameters.coveredDisabilityKinds.orEmpty().toSet()
                val missingKinds = nationalCriminal.disabilityKinds - localKinds
                if (missingKinds.isNotEmpty()) {
                    errors += "Local CRIMINAL_NOTICE rule removes nationally covered disability kinds " +
                        "${missingKinds.joinToString()}; local packs may only broaden, never narrow, national coverage."
                }
                val localCases = localCriminal.parameters.coveredCaseTypes.orEmpty().toSet()
                val missingCases = nationalCriminal.caseTypes - localCases
                if (missingCases.isNotEmpty()) {
                    errors += "Local CRIMINAL_NOTICE rule removes nationally covered case types " +
                        "${missingCases.joinToString()}; local packs may only broaden, never narrow, national coverage."
                }
            }
        }

        if (errors.isNotEmpty()) throw PolicyImportException("Invalid policy pack ${pack.id}: ${errors.joinToString("; ")}")
    }

    data class CriminalNoticeCoverage(
        val disabilityKinds: Set<DisabilityKind>,
        val caseTypes: Set<CaseType>
    )

    fun nationalCriminalNoticeCoverage(): CriminalNoticeCoverage? {
        return db.query { conn ->
            conn.prepareStatement(
                """SELECT r.parameters_json FROM rule r
                   JOIN policy_pack p ON r.policy_pack_id = p.id AND r.policy_pack_version = p.version
                   WHERE p.scope = 'NATIONAL' AND r.rule_type = 'CRIMINAL_NOTICE'
                   ORDER BY p.precedence DESC LIMIT 1"""
            ).use { ps ->
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        val params = json.decodeFromString<RuleParameters>(rs.getString(1))
                        CriminalNoticeCoverage(
                            disabilityKinds = params.coveredDisabilityKinds.orEmpty().toSet(),
                            caseTypes = params.coveredCaseTypes.orEmpty().toSet()
                        )
                    } else null
                }
            }
        }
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

    fun loadPackVersions(pins: List<org.legalaid.domain.PolicyVersionPin>): List<PolicyPack> {
        return db.query { conn ->
            pins.mapNotNull { pin ->
                data class PackHeader(
                    val id: String, val version: Int, val scope: PolicyScope,
                    val jurisdiction: String?, val precedence: Int,
                    val effectiveFrom: String, val effectiveTo: String?,
                    val succeeds: String?, val importedAt: String, val contentHash: String
                )
                val header = conn.prepareStatement(
                    """SELECT id, version, scope, jurisdiction, precedence, effective_from, effective_to, succeeds, imported_at, content_hash
                       FROM policy_pack WHERE id = ? AND version = ?"""
                ).use { ps ->
                    ps.setString(1, pin.policyPackId)
                    ps.setInt(2, pin.version)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) return@mapNotNull null
                        PackHeader(
                            id = rs.getString("id"),
                            version = rs.getInt("version"),
                            scope = PolicyScope.valueOf(rs.getString("scope")),
                            jurisdiction = rs.getString("jurisdiction"),
                            precedence = rs.getInt("precedence"),
                            effectiveFrom = rs.getString("effective_from"),
                            effectiveTo = rs.getString("effective_to"),
                            succeeds = rs.getString("succeeds"),
                            importedAt = rs.getString("imported_at"),
                            contentHash = rs.getString("content_hash")
                        )
                    }
                }

                val rules = conn.prepareStatement(
                    "SELECT id, rule_type, parameters_json FROM rule WHERE policy_pack_id = ? AND policy_pack_version = ?"
                ).use { rps ->
                    rps.setString(1, pin.policyPackId)
                    rps.setInt(2, pin.version)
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
                PolicyPack(
                    id = header.id,
                    version = header.version,
                    scope = header.scope,
                    jurisdiction = header.jurisdiction,
                    precedence = header.precedence,
                    effectiveFrom = header.effectiveFrom,
                    effectiveTo = header.effectiveTo,
                    succeeds = header.succeeds,
                    rules = rules,
                    importedAt = header.importedAt,
                    contentHash = header.contentHash
                )
            }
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
