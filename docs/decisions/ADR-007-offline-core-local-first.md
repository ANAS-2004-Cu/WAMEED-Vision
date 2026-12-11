# ADR-007: Offline Core / Local-First Data Ownership

- **Status**: `Approved`
- **Baseline Authority**: `Phase 0 PRS v1.1`, `Phase 1 Architecture v1.2`

## Context
Blind and low-vision users rely on WAMEED-Vision in indoors, transit, and dead-zone environments, and process highly sensitive personal/biometric surroundings.

## Decision
All core capabilities operate **100% offline** with **local-first data ownership**. `:app` MUST NOT declare `android.permission.INTERNET` and MUST NOT ship network dependencies.

## Consequences
- Core functions pass Airplane Mode verification (`FR-060`, `P2-INT-013`).
- All persistence, model execution, and deletion controls remain strictly local and auditable.
