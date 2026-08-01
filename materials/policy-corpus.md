# Policy corpus

## National pack `NAT-2026-01`

- Effective from `2026-01-01`, precedence `100`.
- `NAT-NO-INCOME`: a disabled applicant with `fixedIncome=false` is eligible without economic-status verification. Reason `ECON_CHECK_WAIVED_NO_FIXED_INCOME`.
- `NAT-CRIMINAL-NOTICE`: a person with disability kind `VISION`, `HEARING`, or `SPEECH` is eligible for notified criminal defense. Reason `CRIMINAL_NOTICE_COVERED`.
- `NAT-INCOME`: otherwise compare integer monthly household income in fen with the active threshold. Reason `INCOME_WITHIN_THRESHOLD` or `INCOME_EXCEEDS_THRESHOLD`.
- Half-open date intervals are `[effectiveFrom, effectiveTo)`; a missing end is open-ended.

## Initial local pack `LOC-RIVER-2026-01`

- Effective from `2026-03-01`, precedence `200`, jurisdiction `RIVER_CITY`.
- Economic threshold is `280000` fen per person per month.
- It may broaden eligibility but may not narrow an eligibility result already granted by a national rule.

## Round-2 pack `LOC-RIVER-2026-02`

- Effective from `2026-09-01`, precedence `210`, succeeds `LOC-RIVER-2026-01`.
- Threshold becomes `320000` fen and low-income certificate `LOW_INCOME_A` grants eligibility.
- Stable reason for the certificate path: `LOCAL_LOW_INCOME_CERTIFICATE`.

## Review fixtures

- `APP-101`: River City, hearing disability, fixed income, criminal notice case, income `600000` fen. National coverage must win.
- `APP-102`: River City, mobility disability, no fixed income, civil case. Economic verification must be waived.
- `APP-103`: River City, mobility disability, fixed income, income `300000` fen, decision date `2026-08-31`; later review date `2026-09-01`.
- Unknown disability kinds, malformed dates, and negative income are validation errors, not automatic ineligibility.

