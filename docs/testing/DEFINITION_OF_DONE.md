# Definition of Done (DoD) — WAMEED-Vision

> **Core Rule (`ADR-010`)**: **A green Gradle build alone NEVER closes a work package.** Compilation and unit tests are necessary baseline hygiene, not proof of architectural, safety, privacy, performance, or device readiness.

## Mandatory Gates for Every Work Package (`WP-*`)

A Work Package (`WP-00` through `WP-10`) may transition to `DONE` only when **all** applicable items below are verified and linked to concrete evidence artifacts:

1. **Scope & Single-WP Integrity**:
   - Changes belong strictly to the single target Work Package (`CONTRIBUTING.md`).
   - Any deviation from `PRS v1.1`, `Architecture v1.2`, `Detailed Design v1.3`, `Feasibility v1.2`, `Implementation Blueprint v1.1`, or an approved `ADR-*` has an approved Change Request (`docs/decisions/CHANGE_REQUEST_TEMPLATE.md`).
2. **Build & Static Analysis**:
   - `./gradlew clean build check` (`gradlew.bat clean build check`) exits `0` with Detekt (`maxIssues: 0`) and Android Lint (`abortOnError = true`, `warningsAsErrors = true`) clean.
3. **Architecture & Boundary Verification (`P2-INT-023`)**:
   - Pure core modules remain free of Android/Runtime/Room dependencies.
   - Zero Feature-to-Adapter imports; zero Agent direct access to DB/runtime/camera/Safety internals (`ADR-013`).
   - `:app/src/main/AndroidManifest.xml` declares zero `android.permission.INTERNET`.
4. **Required Multi-Tier Tests (`ADR-010`)**:
   - **Contract**: Envelope schema, freshness vs completeness separation (`P2-INT-018`), status validation (`P2-INT-019`), buffer lease & native cancellation (`P2-INT-024`).
   - **Quality**: Unit tests, module `README.md` completeness, accessibility (`TalkBack`) checks where UI is touched.
   - **Integration**: All `P2-INT-*` items mapped to the WP executed and passing.
   - **Device & Memory**: For runtime/adapter/feature WPs, measured on reference **Galaxy A23** (and target tiers) confirming separate PSS/RSS/Native/Graphics reporting within **800 MB target + 200 MB margin / 1 GB hard ceiling** (`ADR-012`).
   - **Replacement**: Swappability demonstrated for replaceable adapters/models (`ADR-005`).
5. **Security & Privacy Audit (`SECURITY.md`, `THREAT_MODEL_BASELINE.md`)**:
   - Zero raw camera frames, audio buffers, embeddings, or PII logged.
   - Where persistence/memory is touched: SQLCipher + Keystore encryption verified, consent revocation tested (`P2-INT-020`), and multi-store deletion verified (`DELETION_INCOMPLETE` handling, `P2-INT-021`).
6. **Traceability & Documentation Update**:
   - Every `FR-*`, `SC-*`, `AT-*`, and `P2-INT-*` item owned by the WP in [`docs/testing/traceability.csv`](traceability.csv) is updated with exact `test_id`, `evidence_artifact`, and verified `status`.
   - Relevant `OPEN_DECISIONS.md` (`P3-OD-*`) and `RISK_REGISTER.md` entries are updated with empirical closure evidence.

## Gate G0 Completion Criteria (`WP-00` + `WP-01`)

Gate `G0` closes when:
- `WP-01`: 6 initial modules, locked toolchain (`ADR-015`), CI workflow, module `README.md`s, and automated boundary/manifest guardrails pass `gradlew.bat clean build check`.
- `WP-00`: Root governance files, 16-boundary ownership map, `ADR-001`..`ADR-015`, contract/model-registry baselines, `P3-OD-01`..`P3-OD-14`, and all 117 `traceability.csv` rows pass automated validation under `gradlew.bat check`.
