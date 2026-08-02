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

class ApiException(
    val status: Int,
    val code: String,
    override val message: String,
    val details: List<FieldError> = emptyList(),
) : RuntimeException(message)

fun validationError(errors: List<FieldError>): Nothing =
    throw ApiException(400, "VALIDATION_ERROR", "Request failed validation", errors)

internal inline fun <reified T : Enum<T>> parseEnum(
    field: String,
    raw: String,
    errors: MutableList<FieldError>,
): T? {
    val value = enumValues<T>().firstOrNull { it.name == raw }
    if (value == null) {
        errors += FieldError(
            field, "UNKNOWN_ENUM",
            "Unknown $field '$raw'. Valid values: ${enumValues<T>().joinToString()}",
        )
    }
    return value
}

internal fun parseDate(field: String, raw: String, errors: MutableList<FieldError>): LocalDate? =
    try {
        LocalDate.parse(raw)
    } catch (e: DateTimeParseException) {
        errors += FieldError(field, "MALFORMED_DATE", "Malformed date '$raw'; expected ISO-8601 yyyy-MM-dd")
        null
    }

/** Validate and convert a decision request into engine-ready facts + decision date. */
object DecisionRequestValidator {

    fun validate(req: DecisionRequest): Pair<ApplicantFacts, LocalDate> {
        val errors = mutableListOf<FieldError>()

        if (req.applicantId.isBlank()) {
            errors += FieldError("applicantId", "BLANK", "applicantId must not be blank")
        }
        if (req.jurisdiction.isBlank()) {
            errors += FieldError("jurisdiction", "BLANK", "jurisdiction must not be blank")
        }
        val caseType = parseEnum<CaseType>("caseType", req.caseType, errors)
        val disabilityKind = req.disabilityKind?.let { parseEnum<DisabilityKind>("disabilityKind", it, errors) }
        val certificates = req.certificates.mapNotNull { parseEnum<CertType>("certificates", it, errors) }.toSet()
        if (req.monthlyIncomeFen < 0) {
            errors += FieldError(
                "monthlyIncomeFen", "NEGATIVE_INCOME",
                "monthlyIncomeFen must be >= 0 (got ${req.monthlyIncomeFen}); " +
                    "negative income is rejected, not silently treated as ineligible",
            )
        }
        val date = parseDate("decisionDate", req.decisionDate, errors)

        if (errors.isNotEmpty()) validationError(errors)
        return ApplicantFacts(
            applicantId = req.applicantId,
            jurisdiction = req.jurisdiction,
            caseType = caseType!!,
            disabilityKind = disabilityKind,
            fixedIncome = req.fixedIncome,
            monthlyIncomeFen = req.monthlyIncomeFen,
            certificates = certificates,
        ) to date!!
    }
}

/** Validate and convert an imported policy pack; all problems are reported together. */
object PolicyPackValidator {

    fun validate(req: PolicyPackImport): PolicyPack {
        val errors = mutableListOf<FieldError>()

        if (req.packId.isBlank()) errors += FieldError("packId", "BLANK", "packId must not be blank")
        val level = parseEnum<Level>("level", req.level, errors)
        if (level == Level.LOCAL && req.jurisdiction.isNullOrBlank()) {
            errors += FieldError("jurisdiction", "BLANK", "LOCAL packs require a jurisdiction")
        }
        if (level == Level.NATIONAL && req.jurisdiction != null) {
            errors += FieldError("jurisdiction", "UNEXPECTED", "NATIONAL packs must not carry a jurisdiction")
        }
        val from = parseDate("effectiveFrom", req.effectiveFrom, errors)
        val to = req.effectiveTo?.let { parseDate("effectiveTo", it, errors) }
        if (from != null && to != null && !from.isBefore(to)) {
            errors += FieldError(
                "effectiveTo", "EMPTY_INTERVAL",
                "effective interval [${req.effectiveFrom}, ${req.effectiveTo}) is empty; effectiveTo must be after effectiveFrom",
            )
        }
        if (req.rules.isEmpty()) errors += FieldError("rules", "EMPTY", "a pack must contain at least one rule")

        val ruleIds = mutableSetOf<String>()
        val rules = req.rules.mapIndexedNotNull { i, r ->
            val prefix = "rules[$i]"
            if (r.ruleId.isBlank()) errors += FieldError("$prefix.ruleId", "BLANK", "ruleId must not be blank")
            if (!ruleIds.add(r.ruleId)) {
                errors += FieldError("$prefix.ruleId", "DUPLICATE", "duplicate ruleId '${r.ruleId}' in pack")
            }
            if (r.ruleVersion < 1) {
                errors += FieldError("$prefix.ruleVersion", "INVALID", "ruleVersion must be >= 1")
            }
            val kind = parseEnum<RuleKind>("$prefix.kind", r.kind, errors)
            val kinds = r.disabilityKinds.mapNotNull { parseEnum<DisabilityKind>("$prefix.disabilityKinds", it, errors) }.toSet()
            val certs = r.certificates.mapNotNull { parseEnum<CertType>("$prefix.certificates", it, errors) }.toSet()
            if (r.disabilityKinds.size != r.disabilityKinds.distinct().size) {
                errors += FieldError("$prefix.disabilityKinds", "DUPLICATE", "duplicate disabilityKind entries in rule '${r.ruleId}'")
            }
            if (r.certificates.size != r.certificates.distinct().size) {
                errors += FieldError("$prefix.certificates", "DUPLICATE", "duplicate certificate entries in rule '${r.ruleId}'")
            }
            if (r.reasonEligible.isBlank()) {
                errors += FieldError("$prefix.reasonEligible", "BLANK", "reasonEligible must not be blank")
            }
            when (kind) {
                RuleKind.INCOME_THRESHOLD ->
                    if (r.thresholdFen == null || r.thresholdFen < 0) {
                        errors += FieldError("$prefix.thresholdFen", "INVALID", "INCOME_THRESHOLD rules require thresholdFen >= 0")
                    }
                RuleKind.CRIMINAL_NOTICE_COVERAGE ->
                    if (kinds.isEmpty()) {
                        errors += FieldError("$prefix.disabilityKinds", "EMPTY", "CRIMINAL_NOTICE_COVERAGE rules require disabilityKinds")
                    }
                RuleKind.LOW_INCOME_CERTIFICATE ->
                    if (certs.isEmpty()) {
                        errors += FieldError("$prefix.certificates", "EMPTY", "LOW_INCOME_CERTIFICATE rules require certificates")
                    }
                else -> {}
            }
            if (kind == null) null else RuleSpec(
                ruleId = r.ruleId,
                ruleVersion = r.ruleVersion,
                kind = kind,
                disabilityKinds = kinds,
                thresholdFen = r.thresholdFen,
                certificates = certs,
                reasonEligible = r.reasonEligible,
                reasonIneligible = r.reasonIneligible,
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
}
