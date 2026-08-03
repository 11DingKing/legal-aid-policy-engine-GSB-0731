# Legal Aid Policy Engine

A versioned legal-aid eligibility decision service built with Kotlin, Ktor, and SQLite.
It imports national and local policy packs, accepts applicant facts, and on a given
decision date returns an eligibility result, a stable reason code, the matched rules,
and a human-readable decision trace. Every result is persisted as an **immutable
snapshot bound to the exact policy versions** active at that moment, so later policy
updates never change historical decisions.

## Source material

[materials/policy-corpus.md](materials/policy-corpus.md) is the authoritative business
fixture. Stable IDs, effective dates, precedence, reason codes, and review cases remain
traceable across all rounds.

## Features

- **Versioned policy packs** — national and local packs are imported immutably; re-importing
  the same pack id creates a new version with a content hash.
- **Half-open date intervals** — `[effectiveFrom, effectiveTo)`; a missing end is open-ended.
- **Precedence + broaden-not-narrow** — higher precedence wins; local packs may only broaden
  eligibility, never overturn a national grant. This is enforced three ways:
  - **Import time** — a local income threshold below the national baseline is rejected; a local
    `CRIMINAL_NOTICE` rule that drops any nationally covered disability kind or case type (e.g.
    removing `VISION`) is rejected with a clear message.
  - **Decision time** — any national grant always wins, even when local rules conclude ineligible
    (e.g. APP-101's high income does not defeat criminal-notice coverage).
  - **Property tests** — randomly generated dates/incomes verify the invariant exhaustively.
- **Deterministic reason codes** — `CRIMINAL_NOTICE_COVERED`,
  `ECON_CHECK_WAIVED_NO_FIXED_INCOME`, `INCOME_WITHIN_THRESHOLD`, `INCOME_EXCEEDS_THRESHOLD`,
  `LOCAL_LOW_INCOME_CERTIFICATE`, `NO_ELIGIBILITY_RULE_MATCHED`.
- **Readable trace** — every step records the rule id, policy pack id, pack version,
  precedence, scope, referenced fact fields, parameter values, and a plain-English explanation.
- **Immutable snapshots** — each decision is stored with a facts hash, a policy-version hash,
  the full trace, and the active policy versions. New imports never mutate old snapshots.
- **Review API (fact correction + policy backfill)** — reviews reference an original snapshot
  without rewriting it. A review may apply corrected facts and/or a pinned policy snapshot
  (e.g. a backfilled local version). The result includes field-level diffs, hit/failed reason
  codes, a replayable reason chain, and distinct fact/policy version hashes so concurrent
  fact-correction and policy-backfill reviews produce coexisting conclusions without merging.
- **Concurrent import safety** — importing a pack is serialized inside a transaction with
  in-transaction version allocation and `SQLITE_BUSY` retries. Importing the same content is
  idempotent; importing the *same version with different content* returns `409 Conflict`, and
  only one content hash ever becomes the valid version. Duplicate rule ids or duplicate
  low-income certificate rules within a pack are rejected.
- **Input validation** — unknown disability kinds, unknown case types, malformed dates, and
  negative income return `400` validation errors rather than automatic ineligibility.
- **Concurrency safe** — identical concurrent decisions resolve to one idempotent snapshot;
  distinct facts/dates produce independent snapshots.
- **Property tests** — cover half-open intervals, the broaden-not-narrow invariant, and
  snapshot immutability across policy changes.

## Tech stack

- Kotlin 1.9 / JVM 17
- Ktor 2.3 (Netty server, kotlinx.serialization JSON)
- SQLite via xerial JDBC + HikariCP (WAL, serializable transactions)
- JUnit 5 + Kotest property testing

## Project layout

```
src/main/kotlin/org/legalaid/
  Application.kt              Entry point, wiring, server bootstrap
  config/AppConfig.kt         Environment configuration
  db/                         SQLite connection, migrations, schema
  domain/                     Enums and serializable domain models
  validation/FactValidator.kt Input validation
  policy/                     Policy import, repository, seed packs
  engine/                     DecisionEngine, RuleEvaluator, DecisionService
  snapshot/SnapshotStore.kt   Immutable snapshot persistence
  review/                     ReviewService, ReviewStore, review models (fact correction, policy backfill)
  api/                        Ktor routes and DTOs
src/test/kotlin/org/legalaid/
  engine/                     Review-fixture, boundary, and round-2 tests
  properties/                 Property tests (intervals, broaden-not-narrow combinations)
  snapshot/                   Immutability, replay, and concurrency tests
  review/                     Review service, concurrent fact/policy coexistence, hash and ordering tests
  policy/                     Import conflict and narrowing-clause tests
  api/                        HTTP integration tests
```

## Setup and run

Requires JDK 17. The Gradle wrapper is included.

```bash
# Build and run all tests
./gradlew test

# Start the service (defaults to 0.0.0.0:8080, seeds policy packs on first run)
./gradlew run
```

The SQLite database is created at `data/legalaid.db` by default. Configuration is read from
environment variables:

| Variable            | Default              | Purpose                                   |
|---------------------|----------------------|-------------------------------------------|
| `LEGAL_AID_DB`      | `data/legalaid.db`   | SQLite file path                          |
| `HOST`              | `0.0.0.0`           | Bind host                                 |
| `PORT`              | `8080`               | Bind port                                 |
| `SEED_ON_STARTUP`   | `true`               | Seed the corpus policy packs if the DB is empty |

Migrations run automatically on startup (see [Schema.kt](src/main/kotlin/org/legalaid/db/Schema.kt)).
The schema is fully repeatable — deleting the database file and restarting re-creates and
re-seeds everything.

## Database schema

- `policy_pack(id, version, scope, jurisdiction, precedence, effective_from, effective_to,
  succeeds, imported_at, content_hash)` — primary key `(id, version)`. Each import appends a
  new version; existing rows are never updated.
- `rule(id, policy_pack_id, policy_pack_version, rule_type, parameters_json)` — rules belonging
  to a pack version, with JSON parameters (thresholds, covered disability kinds, etc.).
- `decision_snapshot(snapshot_id, application_id, decision_date, facts_hash, policy_hash,
  facts_json, result, reason_code, policy_versions_json, trace_json, created_at)` — immutable
  decisions. A unique constraint on `(application_id, decision_date, facts_hash, policy_hash)`
  makes identical concurrent decisions idempotent.
- `review(review_id, original_snapshot_id, application_id, original_decision_date, review_date,
  fact_version_hash, policy_version_hash, fact_corrected, policy_backfilled, corrected_facts_json,
  original_result, original_reason_code, review_result, review_reason_code, field_diffs_json,
  reason_code_changes_json, review_trace_json, review_policy_versions_json, created_at)` — immutable
  review records referencing an original snapshot (never rewritten). The unique constraint on
  `(original_snapshot_id, review_date, fact_version_hash, policy_version_hash)` ensures fact-only
  and policy-only reviews of the same original produce distinct, coexisting records.
- `schema_version(version, description, applied_at)` — migration ledger.

## API

All request/response bodies are JSON.

### `GET /health`

```bash
curl http://localhost:8080/health
```
```json
{ "status": "UP", "database": "UP", "seeded": true }
```

### `POST /api/v1/decisions`

Accepts applicant facts and a `decisionDate`, evaluates against the policies active on that
date, persists an immutable snapshot, and returns it.

Request fields:

| Field                   | Type    | Notes                                              |
|-------------------------|---------|----------------------------------------------------|
| `applicationId`         | string  | required, non-blank                                |
| `jurisdiction`          | string  | e.g. `RIVER_CITY`                                  |
| `decisionDate`          | string  | ISO date `yyyy-MM-dd`                              |
| `disabilityKind`        | string  | one of the known disability kinds (nullable)       |
| `hasDisability`         | boolean  | whether the applicant has a disability             |
| `fixedIncome`           | boolean | `false` triggers the no-fixed-income waiver        |
| `monthlyIncomeFen`      | long    | integer monthly household income in fen (>= 0)     |
| `caseType`              | string  | `CIVIL`, `CRIMINAL_NOTICE`, `CRIMINAL_OTHER`       |
| `lowIncomeCertificate`  | string  | e.g. `LOW_INCOME_A` (nullable)                     |

```bash
curl -s -X POST http://localhost:8080/api/v1/decisions \
  -H "Content-Type: application/json" \
  -d '{
    "applicationId":"APP-101",
    "jurisdiction":"RIVER_CITY",
    "decisionDate":"2026-06-15",
    "disabilityKind":"HEARING",
    "hasDisability":true,
    "fixedIncome":true,
    "monthlyIncomeFen":600000,
    "caseType":"CRIMINAL_NOTICE"
  }'
```

The response contains `snapshotId`, `result` (`ELIGIBLE`/`INELIGIBLE`), `reasonCode`,
`policyVersions` (each with pack id, version, precedence, scope, content hash), and a `trace`
array where every step carries the rule id, policy pack id/version, precedence, scope, the
matched `factFields`, parameter values, and a human explanation.

### `GET /api/v1/decisions/{snapshotId}`

Returns a previously persisted snapshot verbatim.

### `GET /api/v1/applications/{applicationId}/decisions`

Lists all snapshots for an application, newest first.

### `GET /api/v1/policies`

Lists all imported policy pack versions with their rules.

### `POST /api/v1/policies/import`

Imports a new policy pack (or a new version of an existing id). Local packs whose income
threshold is below the national baseline, or whose `CRIMINAL_NOTICE` rule drops a nationally
covered disability kind/case type, are rejected (`400`) because local policy may only broaden
eligibility. Packs with duplicate rule ids or duplicate low-income certificate rules are also
rejected.

An optional `version` field may be supplied. When omitted, the next append-only version is
assigned automatically. When supplied, that exact version number is used; if the version already
exists with a different content hash the request fails with `409 Conflict` (a version is immutable
once imported). Importing identical content is idempotent and returns the existing version.

```bash
curl -s -X POST http://localhost:8080/api/v1/policies/import \
  -H "Content-Type: application/json" \
  -d '{
    "id":"LOC-RIVER-2030",
    "scope":"LOCAL",
    "jurisdiction":"RIVER_CITY",
    "precedence":300,
    "effectiveFrom":"2030-01-01",
    "rules":[
      {"id":"LR-2030-TH","ruleType":"INCOME_THRESHOLD","thresholdFen":500000}
    ]
  }'
```

### `POST /api/v1/reviews`

Creates an immutable review of an existing decision. The review references the original snapshot
(which is never modified) and may apply corrected facts and/or a pinned policy snapshot. The
response contains field-level diffs, hit/failed reason codes, and a replayable reason chain.

Request fields:

| Field                  | Type                         | Notes                                                       |
|------------------------|------------------------------|-------------------------------------------------------------|
| `originalSnapshotId`   | string                       | required; the Round 1 snapshot being reviewed               |
| `reviewDate`           | string                       | ISO date to re-evaluate on (may differ from original)       |
| `correctedFacts`       | object                       | optional; corrected applicant facts (fact correction)       |
| `pinnedPolicyVersions` | list of `{policyPackId, version}` | optional; exact policy versions to evaluate against (policy backfill). If omitted, all policies active at `reviewDate` are used. |

```bash
curl -s -X POST http://localhost:8080/api/v1/reviews \
  -H "Content-Type: application/json" \
  -d '{
    "originalSnapshotId":"SNAP-4015191D",
    "reviewDate":"2026-08-31",
    "correctedFacts":{
      "applicationId":"APP-103","jurisdiction":"RIVER_CITY",
      "disabilityKind":"MOBILITY","hasDisability":true,"fixedIncome":true,
      "monthlyIncomeFen":250000,"caseType":"CIVIL"
    }
  }'
```

The response includes:
- `fieldDiffs` — every fact field with `before`, `after`, and `changed`
- `reasonCodeChanges` — each reason code with `inOriginal`, `inReview`, and `change`
  (`HIT`, `FAILED`, `NEWLY_GRANTED`, `NEWLY_DENIED`, `UNCHANGED_GRANTED`, `UNCHANGED_DENIED`)
- `replayChain` — ordered steps with rule id, policy pack id/version, precedence, conclusion, and explanation
- `factVersionHash` / `policyVersionHash` — bind the review to exact fact and policy versions
- `factCorrected` / `policyBackfilled` — flags indicating which kind of change was applied

Concurrent reviews of the same original with different fact/policy versions produce distinct
coexisting review records (different hashes → different `reviewId`); neither modifies the original.

### `GET /api/v1/reviews/{reviewId}`

Returns a persisted review verbatim.

### `GET /api/v1/applications/{applicationId}/reviews`

Lists all reviews for an application, newest first.

### Error codes

- `400` — validation failure (unknown enum, malformed date, negative income, narrowing import,
  duplicate rule/certificate)
- `404` — snapshot or review not found
- `409` — policy version conflict: the requested version already exists with a different content
  hash (or lost a concurrent import race); only one content hash may become the valid version
- `422` — no applicable national policy is active at the decision date (policy gap)

## Policy precedence and decision logic

- **Active packs** at a decision date are those where
  `effective_from <= date < effective_to` (half-open), scoped to the applicant's jurisdiction
  for local packs. National packs apply to every jurisdiction.
- **Precedence** is numeric; higher wins on overlap. The seed packs use `NAT-2026-01`=100,
  `LOC-RIVER-2026-01`=200, `LOC-RIVER-2026-02`=210.
- **Rule evaluation order** within a pack: criminal-notice coverage, no-fixed-income waiver,
  low-income certificate, income threshold.
- **Combination:**
  1. If any *national* rule grants eligibility, the result is `ELIGIBLE` with that reason
     (national coverage cannot be narrowed — e.g. APP-101's high income does not defeat
     criminal-notice coverage).
  2. Otherwise, if any *local* rule grants eligibility, the result is `ELIGIBLE` (local
     broadening — e.g. a raised threshold or low-income certificate).
  3. Otherwise the result is `INELIGIBLE`, using `INCOME_EXCEEDS_THRESHOLD` when an income
     rule was evaluated and exceeded, else `NO_ELIGIBILITY_RULE_MATCHED`.
- **Waiver:** when the no-fixed-income rule matches, income-threshold rules are marked
  `SKIPPED` in the trace ("economic-status verification waived").
- **Overlaps and gaps:** overlapping packs are resolved by precedence; a date with no active
  national pack produces a `422` policy-gap error.

## Seed packs

| Pack id              | Scope   | Precedence | Effective    | Key rules                                                        |
|----------------------|---------|------------|--------------|------------------------------------------------------------------|
| `NAT-2026-01`        | NATIONAL| 100        | 2026-01-01–  | No-fixed-income waiver; VISION/HEARING/SPEECH criminal notice; income threshold 200000 fen |
| `LOC-RIVER-2026-01`  | LOCAL   | 200        | 2026-03-01–  | Income threshold 280000 fen (broadening)                         |
| `LOC-RIVER-2026-02`  | LOCAL   | 210        | 2026-09-01–  | Income threshold 320000 fen; `LOW_INCOME_A` certificate path     |

> **Assumption:** the corpus does not state a numeric national income threshold, so
> `NAT-2026-01` seeds a conservative baseline of **200000 fen**. Both local thresholds are
> higher, which is exactly the broadening direction the corpus requires. Review fixtures
> APP-101/102/103 are unaffected by this value.

## Review fixtures

- **APP-101** — River City, HEARING, fixed income, `CRIMINAL_NOTICE`, income 600000 →
  `ELIGIBLE` / `CRIMINAL_NOTICE_COVERED` (national coverage wins over income excess).
- **APP-102** — River City, MOBILITY, no fixed income, CIVIL → `ELIGIBLE` /
  `ECON_CHECK_WAIVED_NO_FIXED_INCOME` (income check skipped).
- **APP-103** — River City, MOBILITY, fixed income, income 300000:
  - `2026-08-31` (threshold 280000) → `INELIGIBLE` / `INCOME_EXCEEDS_THRESHOLD`
  - `2026-09-01` (threshold 320000) → `ELIGIBLE` / `INCOME_WITHIN_THRESHOLD`

## Tests

```bash
./gradlew test
```

The suite contains 85 tests across 10 test classes, including:

- Review-fixture tests for APP-101/102/103 and trace traceability.
- Validation tests for unknown enums, malformed dates, negative income, unknown certificates.
- Date-boundary tests for half-open intervals (inclusive start, exclusive end), policy gaps,
  and overlapping packs.
- Dedicated `2026-08-31` / `2026-09-01` boundary tests for the LOC-RIVER-2026-02 threshold
  (280000 → 320000) and the `LOW_INCOME_A` certificate path activating on the cutoff.
- **Import conflict tests** — sequential and concurrent imports of the same explicit version with
  different content leave exactly one valid content hash (`409` for losers); identical-content
  concurrent imports collapse to one idempotent version; auto-versioned concurrent imports get
  distinct append-only versions; duplicate rule ids and duplicate certificates are rejected.
- **Narrowing-clause tests** — a local `CRIMINAL_NOTICE` rule effective the same day as the national
  pack that drops `VISION` is rejected at import; a broadening local rule that adds `MOBILITY` is
  accepted while national `VISION` coverage is preserved; national grants can never be overturned by
  local income ineligibility.
- **Review tests** — fact correction produces field-level diffs and reason code changes (HIT/FAILED/
  NEWLY_GRANTED); policy backfill uses new policies without changing facts; two concurrent reviews of
  APP-103 (one fact-only, one policy-only) produce distinct coexisting records without merging and
  without rewriting the original; historical date replay; deterministic fact/policy hashes;
  deterministic trace ordering; idempotent reviews.
- **Property tests** that exhaustively verify half-open interval membership across thousands of
  random dates, the "local can only broaden, never narrow" invariant (thresholds and criminal-notice
  coverage) across random incomes and dates, the inviolability of national criminal-notice
  eligibility, monotonic thresholds across the v1→v2 boundary, and rejection of narrowing imports.
- Snapshot immutability tests: importing new policies does not alter old snapshots; historical
  replay with changed policy creates a new snapshot while the old one remains intact.
- Concurrency tests: 16 identical parallel decisions collapse to one idempotent snapshot;
  parallel decisions with different dates produce independent snapshots.
- HTTP API tests covering health, decisions, validation, policy gaps, snapshot retrieval,
  listing, policy import, `409` version conflict, `400` narrowing/duplicate rejection, and
  review fact correction / `404` handling.

## Known limitations

- **No authentication/authorization** on the API — it is intended as a backend decision
  service behind a trusted boundary.
- **Single jurisdiction per request** — local packs are selected by the applicant's
  `jurisdiction`; cross-jurisdiction conflicts are not modeled.
- **Rule types are fixed** to the four in the corpus (no-fixed-income waiver, criminal-notice,
  income threshold, low-income certificate). Adding a new rule kind requires code changes.
- **National baseline threshold** (200000 fen) is an assumption because the corpus does not
  state a numeric national value; it is seeded in [Seed.kt](src/main/kotlin/org/legalaid/policy/Seed.kt)
  and can be changed there.
- **No soft-delete/redaction** of snapshots — they are append-only and retained indefinitely.
- Policy pack import is validated for the broaden-not-narrow threshold direction, but other
  semantic conflicts between packs (beyond precedence) are not statically analyzed.
