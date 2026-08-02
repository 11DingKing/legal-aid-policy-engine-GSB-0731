package org.legalaid.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class DisabilityKind {
    @SerialName("VISION") VISION,
    @SerialName("HEARING") HEARING,
    @SerialName("SPEECH") SPEECH,
    @SerialName("MOBILITY") MOBILITY,
    @SerialName("INTELLECTUAL") INTELLECTUAL,
    @SerialName("PSYCHIATRIC") PSYCHIATRIC,
    @SerialName("MULTIPLE") MULTIPLE,
    @SerialName("OTHER") OTHER;

    companion object {
        fun fromString(value: String): DisabilityKind? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

@Serializable
enum class CaseType {
    @SerialName("CIVIL") CIVIL,
    @SerialName("CRIMINAL_NOTICE") CRIMINAL_NOTICE,
    @SerialName("CRIMINAL_OTHER") CRIMINAL_OTHER;

    companion object {
        fun fromString(value: String): CaseType? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

@Serializable
enum class PolicyScope {
    @SerialName("NATIONAL") NATIONAL,
    @SerialName("LOCAL") LOCAL
}

@Serializable
enum class RuleType {
    @SerialName("NO_FIXED_INCOME_WAIVER") NO_FIXED_INCOME_WAIVER,
    @SerialName("CRIMINAL_NOTICE") CRIMINAL_NOTICE,
    @SerialName("INCOME_THRESHOLD") INCOME_THRESHOLD,
    @SerialName("LOW_INCOME_CERTIFICATE") LOW_INCOME_CERTIFICATE
}

@Serializable
enum class DecisionResult {
    @SerialName("ELIGIBLE") ELIGIBLE,
    @SerialName("INELIGIBLE") INELIGIBLE
}

@Serializable
enum class ReasonCode {
    @SerialName("ECON_CHECK_WAIVED_NO_FIXED_INCOME") ECON_CHECK_WAIVED_NO_FIXED_INCOME,
    @SerialName("CRIMINAL_NOTICE_COVERED") CRIMINAL_NOTICE_COVERED,
    @SerialName("INCOME_WITHIN_THRESHOLD") INCOME_WITHIN_THRESHOLD,
    @SerialName("INCOME_EXCEEDS_THRESHOLD") INCOME_EXCEEDS_THRESHOLD,
    @SerialName("LOCAL_LOW_INCOME_CERTIFICATE") LOCAL_LOW_INCOME_CERTIFICATE,
    @SerialName("NO_ELIGIBILITY_RULE_MATCHED") NO_ELIGIBILITY_RULE_MATCHED
}
