# Contributing to WAMEED-Vision

This repository implements the offline-first, on-device assistive vision system **WAMEED-Vision** (`com.wameed.vision`) under strict architectural, safety, privacy, and traceability controls.

## Branching & Pull Request Rules

1. **Protected `main` branch**: `main` holds verified work packages (`WP-*`) only. All feature, adapter, and documentation work outside initial bootstrap MUST pass `gradlew.bat clean build check` (Linux/CI: `./gradlew clean build check`) before merge.
2. **Single-WP-per-PR rule**: Each pull request MUST map to **one and only one** work package (`WP-00` through `WP-10`). Mixing work packages or sneaking unrelated module/feature changes into a PR is prohibited.
3. **Commit message convention**: Use Conventional Commits scoped to the work package, e.g.:
   - `docs(wp-00): ...`
   - `chore(wp-01): ...`
   - `feat(wp-03): ...`
4. **Local environment files**: Never commit `local.properties`, keystores (`*.jks`, `*.keystore`), IDE state, or machine-specific absolute paths.

## Baseline & Change Request Rules

1. **Controlling baselines**: `Phase 0 PRS v1.1`, `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`, `Phase 3 Feasibility v1.2`, and `Phase 4 Implementation Blueprint v1.1` are binding.
2. **Change Request (CR) requirement**: Any proposed deviation from an approved requirement (`FR-*`), scenario (`SC-*`), acceptance criterion (`AT-*`), integration gate (`P2-INT-*`), Architecture Decision Record (`ADR-*`), or Open Decision (`P3-OD-*`) MUST be submitted using [`docs/decisions/CHANGE_REQUEST_TEMPLATE.md`](docs/decisions/CHANGE_REQUEST_TEMPLATE.md) and receive explicit **Product Owner** approval before code changes are merged.
3. **Traceability updates**: Every PR closing or advancing a work package must update [`docs/testing/traceability.csv`](docs/testing/traceability.csv) with verified `test_id`, `evidence_artifact`, and `status` values per [`docs/testing/DEFINITION_OF_DONE.md`](docs/testing/DEFINITION_OF_DONE.md).

## No-Regression & Architectural Guardrail Rules

1. **Zero boundary violations**: Pure Kotlin core modules (`:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`) MUST remain free of `android.*`, `androidx.*`, runtime, and persistence imports. Feature modules must NEVER import adapter modules directly.
2. **Offline-only core**: `android.permission.INTERNET` and network client libraries are strictly forbidden unless explicitly re-authorized via an approved ADR and Change Request.
3. **Safety independence**: Safety decisions (`SafetyDecisionState`) MUST remain independent of Agent/LLM authority and MUST NEVER collapse to a naive `isSafe: Boolean`.
4. **Green build is insufficient**: Passing compilation and unit tests alone does not close a work package. Every WP must satisfy all requirements in [`docs/testing/DEFINITION_OF_DONE.md`](docs/testing/DEFINITION_OF_DONE.md).
