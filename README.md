# Legal Aid Policy Engine

A versioned legal-aid eligibility decision service. It imports national and local policy packs,
evaluates applicant facts on a given date, and returns an eligibility result with a **stable reason
code**, the **hit rule**, and a **human-readable trace**. Every result is stored as an **immutable
snapshot bound to the exact policy version** it was decided under, so a later policy import never
changes a past decision, and staff can always explain why a decision was made at the time.

Built with **Kotlin + Ktor + SQLite** (kotlinx.serialization for JSON, JUnit 5 + jqwik for tests).

## Setup & running

Requirements: JDK 17 (a toolchain of 17 is pinned in `build.gradle.kts`). The Gradle wrapper is
committed, so no local Gradle install is needed.

```bash
# Run the automated test suite
./gradlew test

# Run the service (migrates, seeds the baseline corpus on first boot, then serves on :8080)
./gradlew run

# Serve without seeding, or seed without serving
./gradlew run --args="--serve"
./gradlew run --args="--seed"
```

Configuration (CLI flag overrides env var; env var overrides default):

| Setting | Flag           | Env var        | Default       |
|---------|----------------|----------------|---------------|
| DB path | `--db=<path>`  | `LEGAL_AID_DB` | `legalaid.db` |
| Port    | `--port=<n>`   | `PORT`         | `8080`        |

Example: `PORT=8099 LEGAL_AID_DB=/tmp/legalaid.db ./gradlew run`

## Domain model

- **PolicyPack** — an immutable, versioned bundle of rules with `level` (NATIONAL/LOCAL),
  optional `jurisdiction`, half-open effective interval `[effectiveFrom, effectiveTo)`, integer
  `precedence`, and optional `supersedes`.
- **RuleSpec** — `ruleId` + `ruleVersion` + `kind`, plus the parameters and reason codes for that
  kind. Rule kinds: `CRIMINAL_NOTICE_COVERAGE`, `NO_FIXED_INCOME_WAIVER`, `INCOME_THRESHOLD`,
  `LOW_INCOME_CERTIFICATE`.
- **ApplicantFacts** — normalized, validated facts the engine reasons over.
- **DecisionResponse / ReviewResponse** — the immutable snapshots that get persisted.

## Policy precedence & the decision algorithm

For a decision on `date`, the engine:

1. Selects **one national pack** — the highest-`precedence` national pack active on `date` (half-open
   membership). If none is active, the request fails with `422 NO_ACTIVE_NATIONAL_POLICY`.
2. Selects **one local pack** — the highest-`precedence` local pack whose `jurisdiction` matches the
   applicant and that is active on `date` (may be none).
3. Evaluates rule families in a fixed priority order, **national rule first then local**, so a local
   pack can only ever *broaden* the result:
   1. **Criminal-notice coverage** — union of covered disability kinds. A local clause can add kinds
      the national rule omits but can never remove a kind the national rule covers.
   2. **No-fixed-income waiver** — a disabled applicant with `fixedIncome=false` is eligible without
      economic-status verification.
   3. **Low-income certificate** — holding a qualifying certificate grants eligibility regardless of
      income.
   4. **Income threshold** (terminal) — compares `monthlyIncomeFen` against the effective threshold
      using `income <= threshold`. The local threshold overrides the national number, but if the
      national threshold would have granted eligibility while the local one would not, the national
      grant stands (**broaden, never narrow**).

**Half-open dates**: a pack applies iff `effectiveFrom <= date < effectiveTo` (open-ended when
`effectiveTo` is null). The start day is inclusive; the end day is exclusive.

Every evaluated rule emits a **TraceStep** citing the exact `factFields` it read, the
`packId`/`ruleId`/`ruleVersion`, and the `precedence` + `precedenceSource`. The response also
includes a `packSelection` list explaining which active packs were (not) selected and why.

### Seed corpus (`materials/policy-corpus.md`)

| Pack | Level | Effective | Prec | Notes |
|------|-------|-----------|------|-------|
| `NAT-2026-01` | NATIONAL | 2026-01-01 → | 100 | No-income waiver; criminal-notice for VISION/HEARING/SPEECH; income threshold 200000 fen |
| `LOC-RIVER-2026-01` | LOCAL (RIVER_CITY) | 2026-03-01 → | 200 | Income threshold 280000 fen |
| `LOC-RIVER-2026-02` | LOCAL (RIVER_CITY) | 2026-09-01 → | 210 | Income threshold 320000 fen; `LOW_INCOME_A` certificate path |
| `LOC-RIVER-NARROW-2026-01` | LOCAL (RIVER_CITY) | 2026-01-01 → | 150 | A clause that *tries* to narrow criminal-notice coverage to HEARING/SPEECH — proves locals can never narrow a national grant (used in tests, part of `SeedData.ALL`) |

`./gradlew run` seeds the full round-2 corpus — `NAT-2026-01`, `LOC-RIVER-2026-01`,
`LOC-RIVER-2026-02`, and the `LOC-RIVER-NARROW-2026-01` clause. Seeding is idempotent (imports are
immutable), so restarting the service never duplicates or mutates packs.

## Persistence & schema

SQLite, with repeatable, idempotent migrations replayed on boot and recorded in `schema_migrations`
(`src/main/resources/db/migration/`). SQLite allows one writer at a time; all repository work is
serialized on a connection lock and races are resolved by UNIQUE constraints.

- **`policy_packs`** — immutable by `pack_id`. Re-importing byte-identical content is a no-op;
  diverging content for an existing `pack_id` is rejected with `409 PACK_CONFLICT`, so historical
  snapshots can never drift.
- **`decisions`** — immutable snapshots. Idempotency key `(facts_hash, decision_date,
  policy_set_hash)`: the same facts on the same date under the same policy set collapse to one row; a
  changed policy set produces a **new** row and never touches old ones.
- **`reviews`** — separate table; original decisions are never rewritten. Idempotency key
  `(original_decision_id, facts_hash, decision_date, policy_set_hash)`.

`policy_set_hash` is the SHA-256 of the sorted `(packId:contentHash)` pairs actually in scope on the
decision date, which is what makes historical replay stable and new imports non-destructive.

## HTTP API

| Method & path | Purpose |
|---------------|---------|
| `GET /health` | Liveness — `{"status":"ok"}` |
| `GET /policies` | List imported packs (deterministic order) |
| `GET /policies/{packId}` | Fetch one pack (`404 PACK_NOT_FOUND` if missing) |
| `POST /policies/import` | Import a pack (`201 CREATED`, `200 UNCHANGED`, or `409` conflict) |
| `POST /decisions` | Decide eligibility → immutable snapshot (`201`) |
| `GET /decisions/{decisionId}` | Fetch a decision snapshot |
| `POST /reviews` | Re-examine a decision under corrected facts and/or a different policy set |
| `GET /reviews/{reviewId}` | Fetch a review snapshot |

### Examples

```bash
# Decide (APP-101: hearing disability, notified criminal defense) -> CRIMINAL_NOTICE_COVERED
curl -X POST localhost:8080/decisions -H 'Content-Type: application/json' -d '{
  "applicantId":"APP-101","jurisdiction":"RIVER_CITY","caseType":"CRIMINAL_NOTICE",
  "disabilityKind":"HEARING","fixedIncome":true,"monthlyIncomeFen":600000,
  "certificates":[],"decisionDate":"2026-09-15"}'

# Import the round-2 River City pack
curl -X POST localhost:8080/policies/import -H 'Content-Type: application/json' -d '{
  "packId":"LOC-RIVER-2026-02","level":"LOCAL","jurisdiction":"RIVER_CITY",
  "effectiveFrom":"2026-09-01","precedence":210,"supersedes":"LOC-RIVER-2026-01",
  "rules":[
    {"ruleId":"LOC-RIVER-INCOME-2026-02","ruleVersion":1,"kind":"INCOME_THRESHOLD",
     "thresholdFen":320000,"reasonEligible":"INCOME_WITHIN_THRESHOLD","reasonIneligible":"INCOME_EXCEEDS_THRESHOLD"},
    {"ruleId":"LOC-RIVER-CERT-2026-02","ruleVersion":1,"kind":"LOW_INCOME_CERTIFICATE",
     "certificates":["LOW_INCOME_A"],"reasonEligible":"LOCAL_LOW_INCOME_CERTIFICATE"}]}'

# Review: policy backfill (CURRENT mode) — original facts, current packs, new date
curl -X POST localhost:8080/reviews -H 'Content-Type: application/json' -d '{
  "originalDecisionId":"<id>","decisionDate":"2026-09-01","policyMode":"CURRENT"}'

# Review: fact correction (PINNED mode) — corrected income against the ORIGINAL policy set
curl -X POST localhost:8080/reviews -H 'Content-Type: application/json' -d '{
  "originalDecisionId":"<id>","policyMode":"PINNED","factsOverride":{"monthlyIncomeFen":250000}}'
```

### Review modes

- **`PINNED`** (default) — evaluate against the *exact* policy set the original decision used, even
  after later imports. If a pinned pack is gone → `422 REVIEW_POLICY_UNAVAILABLE`; if its content
  changed → `409 POLICY_HASH_MISMATCH` (should not happen given import immutability).
- **`CURRENT`** — evaluate against the packs currently loaded (a *backfill*), keeping the original
  facts unless overridden.

A review reports the facts `diff`, the policy `addedVsOriginal`/`removedVsOriginal`, and a
`reasonTransition` (`GRANTED` / `LOST` / `UNCHANGED`). Reviews are idempotent and never mutate the
original decision.

## Errors

All errors share `{"error":{"code","message","details":[{field,code,message}]}}`.

| HTTP | code | when |
|------|------|------|
| 422 | `VALIDATION_ERROR` | unknown enum, malformed date, negative income, bad pack (details carry `UNKNOWN_ENUM`, `MALFORMED_DATE`, `NEGATIVE_INCOME`, `DUPLICATE`, `EMPTY`, `EMPTY_INTERVAL`, `INVALID`, `BLANK`) |
| 422 | `NO_ACTIVE_NATIONAL_POLICY` | no national pack active on the decision date |
| 422 | `REVIEW_POLICY_UNAVAILABLE` | a pinned pack is no longer available |
| 404 | `DECISION_NOT_FOUND` / `REVIEW_NOT_FOUND` / `PACK_NOT_FOUND` | unknown id |
| 409 | `PACK_CONFLICT` | re-import of an existing `pack_id` with diverging content |
| 409 | `POLICY_HASH_MISMATCH` | pinned pack content changed |

Unknown enum values, malformed dates, and negative income are **validation errors, not automatic
ineligibility** — per the corpus.

## Tests

`./gradlew test` runs 45 tests:

- **DecisionEngineTest** (16) — precedence, half-open boundaries, waiver, certificate path, notice
  coverage union, no-narrow, threshold transitions, trace completeness.
- **PolicyPropertyTest** (10, jqwik) — half-open interval membership/boundaries as properties;
  "a local pack never narrows the national outcome" (income + criminal-notice); the round-2
  combination properties: re-import is idempotent for identical content and 409 for divergent
  content, duplicate certificates in a rule are always rejected, the 2026-08-31 → 2026-09-01
  threshold boundary (280000 → 320000) with the certificate path only broadening, and an arbitrary
  higher local income threshold only broadens the national income result.
- **ApiTest** (9) — health, decide + persist, idempotent replay, import created/unchanged/conflict,
  validation errors, no-national-policy 422, pack listing/lookup, round-2 import leaves old snapshots
  intact while enabling date replay.
- **ReviewApiTest** (7) — PINNED vs CURRENT, historical replay, idempotent replay + fetch,
  verifiable/stable snapshot hashes, deterministic ordering, validation & not-found.
- **ConcurrencyTest** (3) — concurrent identical decisions collapse to one snapshot; concurrent
  imports of one `pack_id` mixing identical and diverging content leave exactly one effective
  content hash (identical copies become no-ops, divergent ones are 409 conflicts); concurrent
  distinct reviews of one decision coexist without merging.

## Known limitations

- **Single-node SQLite.** One writer at a time via a process-level lock; correct and consistent for
  this service, but not horizontally scalable. A multi-node deployment would need a server RDBMS.
- **In-process concurrency only.** Idempotency/immutability guarantees rely on the shared connection
  lock plus DB UNIQUE constraints within one JVM.
- **No auth / rate limiting / pagination.** `GET /policies` returns all packs; there is no
  authentication layer — out of scope for this exercise.
- **`supersedes` is descriptive metadata**, not an automatic deactivator: overlap between an old and
  a new pack is resolved purely by `precedence` and effective dates, which is what makes gaps and
  overlaps explicit and testable.
- **Migrations are forward-only** and split naively on `;`; migration SQL must not contain literal
  semicolons inside statements.
- Docker is intentionally not part of this project.
