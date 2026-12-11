# ADR-010: Contract / Quality / Integration / Device / Replacement Gates

- **Status**: `Approved`
- **Baseline Authority**: `Phase 2 Detailed Design v1.3`, `Phase 4 Implementation Blueprint v1.1`

## Context
Pure unit tests or a green Gradle compile do not prove safety invariants, multi-store deletion integrity, Android permission/process-death resilience, or Galaxy A23 RAM compliance.

## Decision
Require five verification gate tiers across work packages: **Contract**, **Quality** (static analysis & guardrails), **Integration** (`P2-INT-001`..`024`), **Device** (`AT-01`..`14`, `ADR-012`), and **Replacement** (`ADR-005`).

## Consequences
- No work package may close on compilation/unit-test green alone (`docs/testing/DEFINITION_OF_DONE.md`).
- All 117 items in `docs/testing/traceability.csv` map explicitly to test layers and evidence artifacts.
