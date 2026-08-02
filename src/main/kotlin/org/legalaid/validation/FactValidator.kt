package org.legalaid.validation

import org.legalaid.domain.ApplicantFacts
import org.legalaid.domain.CaseType
import org.legalaid.domain.DisabilityKind
import java.time.LocalDate
import java.time.format.DateTimeParseException

sealed class ValidationError(val message: String) {
    data class UnknownDisabilityKind(val value: String) :
        ValidationError("Unknown disability kind: '$value'. Accepted: ${DisabilityKind.entries.joinToString { it.name }}")
    data class UnknownCaseType(val value: String) :
        ValidationError("Unknown case type: '$value'. Accepted: ${CaseType.entries.joinToString { it.name }}")
    data class MalformedDate(val value: String, val detail: String) :
        ValidationError("Malformed date: '$value' ($detail). Expected ISO format yyyy-MM-dd.")
    data class NegativeIncome(val value: Long) :
        ValidationError("Monthly income must not be negative: $value fen.")
    data object MissingApplicationId : ValidationError("applicationId must not be blank.")
    data object MissingJurisdiction : ValidationError("jurisdiction must not be blank.")
    data object MissingCaseType : ValidationError("caseType must not be blank.")
    data class UnknownCertificate(val value: String) :
        ValidationError("Unknown low-income certificate: '$value'.")
}

class ValidationException(val errors: List<ValidationError>) :
    RuntimeException("Validation failed: ${errors.joinToString("; ") { it.message }}")

object FactValidator {

    private val knownCertificates = setOf("LOW_INCOME_A", "LOW_INCOME_B", "NONE")

    fun validate(facts: ApplicantFacts, decisionDate: String): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()

        if (facts.applicationId.isBlank()) errors += ValidationError.MissingApplicationId
        if (facts.jurisdiction.isBlank()) errors += ValidationError.MissingJurisdiction
        if (facts.caseType.isBlank()) {
            errors += ValidationError.MissingCaseType
        } else {
            when (CaseType.fromString(facts.caseType)) {
                null -> errors += ValidationError.UnknownCaseType(facts.caseType)
                else -> {}
            }
        }

        validateDate(decisionDate)?.let { errors += it }

        facts.disabilityKind?.let { kind ->
            if (kind.isNotBlank() && DisabilityKind.fromString(kind) == null) {
                errors += ValidationError.UnknownDisabilityKind(kind)
            }
        }

        facts.monthlyIncomeFen?.let { income ->
            if (income < 0) errors += ValidationError.NegativeIncome(income)
        }

        facts.lowIncomeCertificate?.let { cert ->
            if (cert.isNotBlank() && cert !in knownCertificates) {
                errors += ValidationError.UnknownCertificate(cert)
            }
        }

        return errors
    }

    fun validateDate(date: String): ValidationError? {
        return try {
            LocalDate.parse(date)
            null
        } catch (e: DateTimeParseException) {
            ValidationError.MalformedDate(date, e.parsedString.ifBlank { "unparseable" })
        }
    }

    fun requireValid(facts: ApplicantFacts, decisionDate: String) {
        val errors = validate(facts, decisionDate)
        if (errors.isNotEmpty()) throw ValidationException(errors)
    }
}
