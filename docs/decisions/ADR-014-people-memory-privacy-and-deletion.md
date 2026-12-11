# ADR-014: People Memory Privacy Isolation, Consent & Coordinated Deletion

- **Status**: `Approved`
- **Baseline Authority**: `Phase 0 PRS v1.1`, `Phase 2 Detailed Design v1.3`

## Context
Person registration and face recognition (`FR-026`–`FR-031`, `SC-07`) introduce severe biometric privacy and false-attribution risks if mixed with object memory, run open-set, or leave orphaned embeddings after deletion.

## Decision
Enforce:
1. **Explicit revocable consent** (`FR-026`, `P2-INT-020` immediate halt on revocation).
2. **Closed-set matching only** (`FR-028`) with strict rejection on insufficient confidence (`FR-029`, `AT-04`).
3. **Profile & embedding isolation** across users and away from object embeddings (`FR-027`, `FR-031`, `FR-053`).
4. **Coordinated multi-store deletion** across DB, files, embeddings, vector index, and caches, surfacing **`DELETION_INCOMPLETE`** on any single-store failure (`FR-030`, `P2-INT-015`, `P2-INT-021`).

## Consequences
- No silent partial deletion or late-result identity leakage after consent revocation is permitted.
- UI/presentation must expose clear consent and deletion controls (`FR-055`).
