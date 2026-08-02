package legalaid.api

import legalaid.model.ApplicantFacts
import legalaid.model.CaseType
import legalaid.model.CertType
import legalaid.model.DisabilityKind
import legalaid.model.Level
import legalaid.model.PolicyPack
import legalaid.model.RuleKind
import legalaid.model.RuleSpec
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Carries an HTTP status plus a machine-readable code and per-field details for the API layer. */
class ApiException(
    val status: Int,
    val code: String,
    override val message: String,
    val details: List<FieldError> = emptyList(),
) : RuntimeException(message)

/** Throws a 422 validation error carrying every collected field error. Never returns. */
fun validationError(errors: List<FieldError>): Nothing =
    throw ApiException(422, "VALIDATION_ERROR", "Request failed validation", errors)

/** Parse an enum by name, recording an UNKNOWN_ENUM field error (returns null) on failure. */
inline fun <reified T : Enum<T>> parseEnum(raw: String, field: String, errors: MutableList<FieldError>): T? =
    try {
        enumValueOf<T>(raw)
    } catch (e: IllegalArgumentException) {
        errors += FieldError(field, "UNKNOWN_ENUM", "unknown value '$raw' for $field")
        null
    }

/** Parse an ISO date, recording a MALFORMED_DATE field error (returns null) on failure. */
fun parseDate(raw: String, field: String, errors: MutableList<FieldError>): LocalDate? =
    try {
        LocalDate.parse(raw)
    } catch (e: DateTimeParseException) {
        errors += FieldError(field, "MALFORMED_DATE", "$field must be an ISO date (yyyy-MM-dd)")
        null
    }

/** Validates a wire decision request into normalized facts + date, or throws a 422. */
object DecisionRequestValidator {
    fun validate(req: DecisionRequest): Pair<ApplicantFacts, LocalDate> {
        val errors = mutableListOf<FieldError>()

        if (req.applicantId.isBlank()) errors += FieldError("applicantId", "BLANK", "applicantId must not be blank")
        if (req.jurisdiction.isBlank()) errors += FieldError("jurisdiction", "BLANK", "jurisdiction must not be blank")

        val caseType = parseEnum<CaseType>(req.caseType, "caseType", errors)
        val disabilityKind = req.disabilityKind?.let { parseEnum<DisabilityKind>(it, "disabilityKind", errors) }
        val certificates = req.certificates.mapNotNull { parseEnum<CertType>(it, "certificates", errors) }.toSet()
        if (req.monthlyIncomeFen < 0) {
            errors += FieldError("monthlyIncomeFen", "NEGATIVE_INCOME", "monthlyIncomeFen must be >= 0")
        }
        val date = parseDate(req.decisionDate, "decisionDate", errors)

        if (errors.isNotEmpty()) validationError(errors)

        val facts = ApplicantFacts(
            applicantId = req.applicantId,
            jurisdiction = req.jurisdiction,
            caseType = caseType!!,
            disabilityKind = disabilityKind,
            fixedIncome = req.fixedIncome,
            monthlyIncomeFen = req.monthlyIncomeFen,
            certificates = certificates,
        )
        return facts to date!!
    }
}

/** Validates a wire policy-pack import into a domain [PolicyPack], or throws a 422. */
object PolicyPackValidator {
    fun validate(req: PolicyPackImport): PolicyPack {
        val errors = mutableListOf<FieldError>()

        if (req.packId.isBlank()) errors += FieldError("packId", "BLANK", "packId must not be blank")
        val level = parseEnum<Level>(req.level, "level", errors)
        when (level) {
            Level.LOCAL -> if (req.jurisdiction.isNullOrBlank()) {
                errors += FieldError("jurisdiction", "INVALID", "LOCAL packs require a jurisdiction")
            }
            Level.NATIONAL -> if (!req.jurisdiction.isNullOrBlank()) {
                errors += FieldError("jurisdiction", "INVALID", "NATIONAL packs must not carry a jurisdiction")
            }
            null -> {}
        }

        val from = parseDate(req.effectiveFrom, "effectiveFrom", errors)
        val to = req.effectiveTo?.let { parseDate(it, "effectiveTo", errors) }
        if (from != null && to != null && !to.isAfter(from)) {
            errors += FieldError("effectiveTo", "EMPTY_INTERVAL", "effectiveTo must be strictly after effectiveFrom")
        }

        if (req.rules.isEmpty()) errors += FieldError("rules", "EMPTY", "a pack must contain at least one rule")
        val seenRuleIds = mutableSetOf<String>()
        val rules = req.rules.mapIndexedNotNull { idx, r ->
            val prefix = "rules[$idx]"
            if (r.ruleId.isBlank()) errors += FieldError("$prefix.ruleId", "BLANK", "ruleId must not be blank")
            if (!seenRuleIds.add(r.ruleId)) errors += FieldError("$prefix.ruleId", "DUPLICATE", "duplicate ruleId ${r.ruleId}")
            if (r.ruleVersion < 1) errors += FieldError("$prefix.ruleVersion", "INVALID", "ruleVersion must be >= 1")
            if (r.reasonEligible.isBlank()) errors += FieldError("$prefix.reasonEligible", "BLANK", "reasonEligible must not be blank")

            val kind = parseEnum<RuleKind>(r.kind, "$prefix.kind", errors)
            val disabilityKinds = parseDistinctEnums<DisabilityKind>(r.disabilityKinds, "$prefix.disabilityKinds", errors)
            val certificates = parseDistinctEnums<CertType>(r.certificates, "$prefix.certificates", errors)

            when (kind) {
                RuleKind.INCOME_THRESHOLD -> if (r.thresholdFen == null || r.thresholdFen < 0) {
                    errors += FieldError("$prefix.thresholdFen", "INVALID", "INCOME_THRESHOLD rules require thresholdFen >= 0")
                }
                RuleKind.CRIMINAL_NOTICE_COVERAGE -> if (disabilityKinds.isEmpty()) {
                    errors += FieldError("$prefix.disabilityKinds", "INVALID", "CRIMINAL_NOTICE_COVERAGE rules require disabilityKinds")
                }
                RuleKind.LOW_INCOME_CERTIFICATE -> if (certificates.isEmpty()) {
                    errors += FieldError("$prefix.certificates", "INVALID", "LOW_INCOME_CERTIFICATE rules require certificates")
                }
                RuleKind.NO_FIXED_INCOME_WAIVER, null -> {}
            }
            if (kind == null) null else RuleSpec(
                ruleId = r.ruleId,
                ruleVersion = r.ruleVersion,
                kind = kind,
                disabilityKinds = disabilityKinds,
                thresholdFen = r.thresholdFen,
                certificates = certificates,
                reasonEligible = r.reasonEligible,
                reasonIneligible = r.reasonIneligible ?: r.reasonEligible,
            )
        }

        if (errors.isNotEmpty()) validationError(errors)

        return PolicyPack(
            packId = req.packId,
            level = level!!,
            jurisdiction = req.jurisdiction,
            effectiveFrom = req.effectiveFrom,
            effectiveTo = req.effectiveTo,
            precedence = req.precedence,
            supersedes = req.supersedes,
            rules = rules,
        )
    }

    private inline fun <reified T : Enum<T>> parseDistinctEnums(
        raw: List<String>,
        field: String,
        errors: MutableList<FieldError>,
    ): Set<T> {
        val seen = mutableSetOf<T>()
        for (value in raw) {
            val parsed = parseEnum<T>(value, field, errors) ?: continue
            if (!seen.add(parsed)) {
                errors += FieldError(field, "DUPLICATE", "duplicate value '$value' for $field")
            }
        }
        return seen
    }
}
