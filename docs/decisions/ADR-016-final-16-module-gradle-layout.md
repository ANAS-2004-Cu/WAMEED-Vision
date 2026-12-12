# ADR-016: Final 16-Module Gradle Architecture Layout

- **Status**: `Accepted` (`WP-10` / `Gate G6`)
- **Supersedes Open Decision**: Gradle Module Count deferred in `ADR-015`

## Context
`ADR-015` established the initial 6-module Gradle foundation during `WP-01` while keeping whether subsequent logical boundaries would become Gradle modules or internal packages explicitly open. Across `WP-02` through `WP-10`, each bounded system was extracted into an independent, static-analysis-checked Gradle submodule, culminating with `:presentation` in `WP-10`.

## Decision
WAMEED Vision adopts a strict **16-module Modular Monolith Gradle layout**:

- **Shell & Presentation (2)**: `:app`, `:presentation`
- **Pure-JVM Core (5)**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`
- **Pure-JVM Feature Modules (6)**: `:features:perception`, `:features:spatial-safety`, `:features:voice`, `:features:memory`, `:features:navigation`, `:features:agent`
- **Android Platform/Runtime/Storage Adapters (3)**: `:adapters:android`, `:adapters:ai-runtime`, `:adapters:persistence`

## Enforced Dependency Invariants (`ArchitectureGuardrailTest` / `P2-INT-023`)
1. Zero cycles across all 16 modules.
2. Pure-JVM modules (`:core:*` and `:features:*`) contain zero `android.*` / `androidx.*` imports or concrete ML/DB/Camera dependencies.
3. Zero Feature-to-Feature direct dependencies and zero Feature-to-Adapter dependencies.
4. `:presentation` depends exclusively on `:core:common`, `:core:domain`, `:core:application`, and AndroidX/Coroutines UI libraries (zero `:core:contracts`, `:features:*`, or `:adapters:*`).
5. Zero `android.permission.INTERNET` across every `AndroidManifest.xml`.
