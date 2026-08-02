# Legal Aid Policy Engine

Versioned legal-aid eligibility decision service. It imports national and local policy
packs, accepts applicant facts, and returns — for a requested decision date — an
eligibility result with a stable reason code, the rules that fired, and a human-readable
trace. Every decision is persisted as an immutable snapshot bound to the exact policy
versions used, so staff can later explain _why_ a past decision was made even after
policies have been updated.

Business fixtures (stable IDs, effective dates, precedence, reason codes, review cases)
come from `materials/policy-corpus.md`.

## Setup

Requirements: JDK 17+. No Docker.

```bash
./gradlew test          # unit + API + concurrency + property-based tests
./gradlew run           # migrate, seed baseline packs if DB is empty, serve on :8080
./gradlew run --args="seed"                    # import ALL corpus packs (incl. round-2) and exit
./gradlew run --args="serve --db=/tmp/x.db --port=9090"
```

Environment variables `LEGAL_AID_DB` and `PORT` are honoured as well. The database is a
single SQLite file (`legalaid.db` by default), WAL mode. On an empty database the server
seeds all corpus packs (`NAT-2026-01`, `LOC-RIVER-2026-01`, `LOC-RIVER-2026-02`) plus the
adversarial fixture `LOC-RIVER-NARROW-2026-01` (a local clause effective the same day as
the national pack that attempts to drop VISION from notified criminal-defense coverage —
retained to prove the never-narrow guarantee). `LOC-RIVER-2026-02` can equally be imported
later through the API, mirroring how the corpus introduces it in round 2.

## Schema

`src/main/resources/db/migration/V1__init.sql` (repeatable runner in `Database.migrate()`,
tracked in `schema_migrations`):

- `policy_packs(pack_id PK, level, jurisdiction, effective_from, effective_to, precedence,
supersedes, content_json, content_hash, imported_at)` — packs are **immutable**:
  re-importing identical content is a no-op, diverging content for an existing `pack_id`
  is rejected with `409 POLICY_CONFLICT`.
- `decisions(decision_id PK, applicant_id, decision_date, facts_json, facts_hash,
policy_pack_ids, policy_set_hash, eligible, reason_code, decisive_rule_id,
decisive_pack_id, snapshot_json, created_at, UNIQUE(facts_hash, decision_date,
policy_set_hash))` — one row per unique (facts, date, policy set). The unique key makes
  replays idempotent and collapses concurrent identical requests to a single snapshot.
- `reviews(review_id PK, original_decision_id, decision_date, facts_json, facts_hash,
policy_pack_ids, policy_set_hash, eligible, reason_code, review_json, created_at,
UNIQUE(original_decision_id, facts_hash, decision_date, policy_set_hash))` (migration
  V2) — review conclusions coexist per (fact version, policy set) without touching the
  original decision row.

`policy_set_hash` = SHA-256 over the `packId:contentHash` pairs of the packs selected for
that decision; a policy import that changes the active set therefore produces _new_ rows
and can never mutate old snapshots.

## API

### `GET /health`

```json
{ "status": "ok", "policyPacks": "2", "decisions": "0" }
```

### `POST /decisions`

```bash
curl -X POST localhost:8080/decisions -H 'Content-Type: application/json' -d '{
  "applicantId":"APP-103","jurisdiction":"RIVER_CITY","caseType":"CIVIL",
  "disabilityKind":"MOBILITY","fixedIncome":true,"monthlyIncomeFen":300000,
  "decisionDate":"2026-08-31"}'
```

Response (abridged): `eligible`, `reasonCode`, `decisiveRule{ruleId, ruleVersion, packId}`,
`appliedThresholdFen`, `factsHash`, `policyPacks[{packId, contentHash}]`, `policySetHash`,
`explanation`, and `trace[]` where each step carries `ruleId`, `ruleVersion`, `packId`,
`level`, `precedence`, `precedenceSource`, the `factFields` it inspected, an outcome
(`ELIGIBLE / NOT_MATCHED / INELIGIBLE / SKIPPED`) and a readable message. `packSelection[]`
records which packs were considered, which were skipped (gap / other jurisdiction /
overlap superseded) and why.

Repeating the same request returns the same `decisionId` (idempotent replay).

### `GET /decisions/{decisionId}` / `GET /decisions?applicantId=...`

Fetch one immutable snapshot, or the decision history of an applicant.

### `POST /reviews`

Re-examines an original decision without rewriting it. Two independent dimensions:

- **Fact correction** — `factsOverride` merges over the ORIGINAL facts (null fields keep
  original values), producing a new fact version with its own `factsHash`.
- **Policy backfill** — `policyMode=PINNED` (default) re-decides against the exact pack
  versions bound in the original snapshot (verified by content hash);
  `policyMode=CURRENT` re-decides against the packs imported now.

```bash
curl -X POST localhost:8080/reviews -H 'Content-Type: application/json' -d '{
  "originalDecisionId":"DEC-...","factsOverride":{"monthlyIncomeFen":250000}}'
curl -X POST localhost:8080/reviews -H 'Content-Type: application/json' -d '{
  "originalDecisionId":"DEC-...","policyMode":"CURRENT","decisionDate":"2026-09-01"}'
```

The response references the original snapshot (`original`), the fact version used
(`factVersion.source` = `ORIGINAL_SNAPSHOT` or `ORIGINAL_WITH_OVERRIDES`, with a
field-level `diff` in declared field order), the policy version used (`policyVersion`
with `addedVsOriginal` / `removedVsOriginal`), the full trace, and the reason transition:
`reasonTransition.transition` = `GRANTED | LOST | UNCHANGED`, plus
`invalidatedReasonCodes` (the original decisive reason when it no longer holds) and
`hitReasonCodes` (the review's decisive reason). A correction review therefore never sees
backfilled packs unless `CURRENT` is requested, and a backfill review never sees corrected
facts unless an override is supplied — the two changes cannot be merged by accident.

Reviews are idempotent on (original decision, fact version, date, policy set) and stored
in their own table (`reviews`, migration V2): the original decision row is never touched.

### `GET /reviews/{reviewId}` / `GET /reviews?originalDecisionId=...`

Fetch one review, or all reviews of a decision (ordered by `created_at, review_id`).

### `POST /policies/import`

Imports a pack. `201 CREATED` on insert, `200 UNCHANGED` on identical re-import,
`409 POLICY_CONFLICT` when the `packId` exists with different content, `400
VALIDATION_ERROR` with per-field details otherwise (including `DUPLICATE` certificate or
disability-kind entries inside one rule). Imports are atomic under a lock: concurrent
imports of the same `packId` commit exactly one content hash — requests matching the
committed content succeed (one `CREATED`, the rest `UNCHANGED`), diverging content is
rejected with `409`. Example body for the round-2 pack:

```json
{
  "packId": "LOC-RIVER-2026-02",
  "level": "LOCAL",
  "jurisdiction": "RIVER_CITY",
  "effectiveFrom": "2026-09-01",
  "precedence": 210,
  "supersedes": "LOC-RIVER-2026-01",
  "rules": [
    {
      "ruleId": "LOC-RIVER-INCOME-2026-02",
      "ruleVersion": 1,
      "kind": "INCOME_THRESHOLD",
      "thresholdFen": 320000,
      "reasonEligible": "INCOME_WITHIN_THRESHOLD",
      "reasonIneligible": "INCOME_EXCEEDS_THRESHOLD"
    },
    {
      "ruleId": "LOC-RIVER-CERT-2026-02",
      "ruleVersion": 1,
      "kind": "LOW_INCOME_CERTIFICATE",
      "certificates": ["LOW_INCOME_A"],
      "reasonEligible": "LOCAL_LOW_INCOME_CERTIFICATE"
    }
  ]
}
```

### `GET /policies` / `GET /policies/{packId}`

List / inspect imported packs with their content hashes.

### Errors

`{"error":{"code","message","details":[{"field","code","message"}]}}`. Unknown enum values
(e.g. `disabilityKind: "PSYCHIC"`), malformed dates (`2026-13-01`) and negative income are
`400 VALIDATION_ERROR` — never silent ineligibility. A decision date with no active
national pack is `422 NO_ACTIVE_NATIONAL_POLICY`.

## Decision model and precedence

- Effective intervals are **half-open** `[effectiveFrom, effectiveTo)`; a missing end is
  open-ended. Active on `effectiveFrom`, inactive on `effectiveTo`.
- Pack selection per scope (national / local-for-jurisdiction): among overlapping active
  packs the **highest `precedence`** wins (ties: later `effectiveFrom`, then `packId` —
  deterministic). Interval gaps simply mean that scope contributes no pack; overlaps are
  resolved, and both cases are recorded in `packSelection`.
- Rule evaluation order (first grant wins; later steps traced as `SKIPPED`):
  1. `CRIMINAL_NOTICE_COVERAGE` — national: `caseType=CRIMINAL_NOTICE` and
     `disabilityKind ∈ {VISION, HEARING, SPEECH}` → `CRIMINAL_NOTICE_COVERED`.
  2. `NO_FIXED_INCOME_WAIVER` — national: disabled applicant with `fixedIncome=false` →
     `ECON_CHECK_WAIVED_NO_FIXED_INCOME` (no economic verification).
  3. `INCOME_THRESHOLD` — national: income ≤ national threshold → `INCOME_WITHIN_THRESHOLD`.
  4. `CRIMINAL_NOTICE_COVERAGE` — local broadening: may ADD covered disability kinds, may
     never REMOVE a kind the national rule covers (a narrowing clause is traced as
     `SKIPPED` with an explicit "cannot narrow" message).
  5. `LOW_INCOME_CERTIFICATE` — local broadening → `LOCAL_LOW_INCOME_CERTIFICATE`.
  6. `INCOME_THRESHOLD` — local broadening (higher local threshold) →
     `INCOME_WITHIN_THRESHOLD`; otherwise `INCOME_EXCEEDS_THRESHOLD` against the most
     permissive active threshold.
- **Local packs may broaden but never narrow**: every national rule is evaluated before any
  local path, so a local pack can neither revoke nor pre-empt a national grant (property
  tested), a local threshold below the national one cannot refuse anyone the national
  level accepts, and a local criminal-notice clause excluding VISION cannot revoke the
  national `CRIMINAL_NOTICE_COVERED` grant.
- Income comparison is `income <= threshold` (equal is within). Amounts are integer fen.

Corpus review fixtures: APP-101 → `CRIMINAL_NOTICE_COVERED` (national wins over local
precedence); APP-102 → `ECON_CHECK_WAIVED_NO_FIXED_INCOME`; APP-103 →
`INCOME_EXCEEDS_THRESHOLD` (threshold 280000) on 2026-08-31, `INCOME_WITHIN_THRESHOLD`
(320000, pack `LOC-RIVER-2026-02`) on 2026-09-01.

## Tests

`./gradlew test` runs 41 tests:

- `DecisionEngineTest` — corpus fixtures, date boundaries (2026-03-01, 2026-08-31 vs
  2026-09-01), overlap resolution, jurisdiction fallback, no-narrowing (threshold and the
  same-day `LOC-RIVER-NARROW-2026-01` criminal-notice clause), local broadening of notice
  coverage, certificate path.
- `ApiTest` — health, import (create / unchanged / conflict / duplicate-certificate
  rejection), validation errors, 422, snapshot immutability across a later import,
  historical-date replay, history.
- `ReviewApiTest` — fact-correction reviews pinned to the original policy set, policy-
  backfill reviews on current packs, field-level diffs, hit/invalidated reason codes,
  idempotent review replay, verifiable snapshot hashes, deterministic ordering of diffs /
  pack selection / policy diffs, review validation errors.
- `ConcurrencyTest` — 24 concurrent identical decisions converge to one snapshot row; 17
  concurrent imports of one pack (16 identical + 1 diverging) commit exactly one content
  hash; 16 concurrent APP-103 reviews (8 fact-correction + 8 policy-backfill) produce
  exactly two coexisting conclusions that are not merged.
- `PolicyPropertyTest` (jqwik, JUnit platform) — property tests for half-open interval
  membership and boundaries; "local broadens but never narrows" over generated facts and
  thresholds; the 2026-08-31/2026-09-01 transition combined with the `LOW_INCOME_A`
  certificate path; local criminal-notice clauses over generated kind sets (never narrow,
  only broaden); interval-correct pack selection at arbitrary dates.

## Known limitations

- The corpus does not state the national income threshold; it is modelled as **200000 fen**
  in the seed pack (any value below the local 280000 preserves the corpus outcomes).
- Single shared JDBC connection guarded by a lock — correct and sufficient for SQLite's
  single-writer model, but throughput is bounded; horizontal scaling would need a client/server DB.
- The migration runner splits on `;` after stripping `--` comment lines; it does not parse
  SQL string literals or triggers containing semicolons.
- One national pack scope and one local pack per jurisdiction participate in a decision
  (overlap collapses to the highest precedence); multiple _distinct_ local jurisdictions in
  one decision are out of scope.
- No authentication/authorization on the API.
- Reason codes are free-form strings owned by the packs; the engine guarantees stability by
  storing them verbatim in snapshots, not by a central registry.
- `factsOverride` uses JSON null as "keep the original value", so a review cannot clear an
  optional fact field (e.g. remove a disabilityKind) — only replace it.
- A `PINNED` review re-executes against pack contents re-fetched by `packId` and verified
  by content hash; it does not reconstruct packs from the snapshot itself (snapshots store
  pack references, not full pack contents).
