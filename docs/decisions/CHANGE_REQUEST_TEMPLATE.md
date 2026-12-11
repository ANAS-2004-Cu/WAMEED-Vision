# Change Request (CR) Template — WAMEED-Vision

> Any deviation from `Phase 0 PRS v1.1`, `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`, `Phase 3 Feasibility v1.2`, `Phase 4 Implementation Blueprint v1.1`, or an approved `ADR-*` MUST be submitted via this template and approved by the **Product Owner** before implementation.

## Change Request Metadata

- **CR ID**: `CR-YYYY-NNN`
- **Date**: `YYYY-MM-DD`
- **Author**: `Name / Role`
- **Target Work Package**: `WP-XX`
- **Status**: `Proposed | Under Review | Approved | Rejected`

## 1. Affected Baseline IDs

List every affected ID (from `docs/testing/traceability.csv`, `docs/decisions/ADR-INDEX.md`, and `docs/implementation/OPEN_DECISIONS.md`):
- **Functional Requirements (`FR-*`)**:
- **User Scenarios (`SC-*`)**:
- **Acceptance Tests (`AT-*`)**:
- **Integration Gates (`P2-INT-*`)**:
- **ADRs (`ADR-*`)**:
- **Open Decisions (`P3-OD-*`)**:

## 2. Proposed Change & Justification

- **Current Baseline Requirement**:
- **Proposed Deviation / Update**:
- **Technical / Product Justification**:

## 3. Architectural, Safety & Privacy Impact

- **Module Ownership & Dependency Impact** (`MODULE_OWNERSHIP_MAP.md`):
- **Safety Invariant Impact** (`FR-056`, `FR-057`, `FR-058`, `SafetyDecisionState`, Safety/Agent separation):
- **Privacy & Offline Impact** (`SECURITY.md`, `ADR-007`, `ADR-014`):
- **Memory & Thermal Budget Impact** (`ADR-012` 800MB target + 200MB margin / 1GB ceiling):

## 4. Risks & Mitigations

| Risk | Severity | Mitigation |
|------|----------|------------|
| | | |

## 5. Required Regression & Verification Tests

- New or updated unit, contract, architecture, integration, or device tests required:
- Traceability CSV updates required (`test_id`, `evidence_artifact`, `status`):

## 6. Approval

- **Architecture Reviewer**: `Name / Date / Sign-off`
- **Safety / Privacy Reviewer**: `Name / Date / Sign-off`
- **Product Owner Approval (Mandatory)**: `Name / Date / Decision`
