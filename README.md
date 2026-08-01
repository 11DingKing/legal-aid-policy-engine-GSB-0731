# Legal Aid Policy Engine

Blank 0-1 baseline for a versioned legal-aid eligibility decision service. There is intentionally no implementation or reference test suite in `main`.

## Source material

`materials/policy-corpus.md` is the authoritative business fixture. Stable IDs, effective dates, precedence, reason codes, and review cases must remain traceable across all rounds.

## Required delivery contract

- Kotlin with Ktor and SQLite.
- HTTP API, persistence, migrations or repeatable schema setup, automated tests, and seed/import support.
- Decisions are immutable snapshots tied to one policy version and expose deterministic reason codes and a readable trace.
- Native verification after implementation: `./gradlew test`, `./gradlew run`, then exercise the documented health and decision endpoints.
- README must document setup, schema, API examples, policy precedence, and known limitations.

Docker is not part of this project contract.

