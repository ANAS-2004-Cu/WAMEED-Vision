# WAMEED-Vision (`com.wameed.vision`)

Offline-first, on-device assistive vision system for blind and low-vision users, built on a strict modular clean-architecture foundation.

## Purpose & Ownership
`WAMEED-Vision` provides the root multi-module Android + pure-Kotlin JVM repository, locked toolchain (`Gradle 8.9`, `AGP 8.7.3`, `Kotlin 2.0.21`, `KSP 2.0.21-1.0.28`, `JDK 21`), shared build conventions (`build-logic/convention-plugins`), static analysis (`Detekt` + Android `Lint`), and automated architecture boundary guardrails (`WP-01`).

## Structure
- `build-logic/convention-plugins`: Included Gradle build providing shared JVM, Android application, Detekt, Lint, and test conventions.
- `:app` (`app/`): Composition root shell (`WameedApplication`, TalkBack-accessible `MainActivity` placeholder).
- `:core:common` (`core/common/`): Pure Kotlin primitives (`Clock`, `IdGenerator`, `AppResult`, `DomainError`).
- `:core:contracts` (`core/contracts/`): Typed event envelopes, freshness/completeness/frame/lease enums, and port markers.
- `:core:domain` (`core/domain/`): Pure domain entities and safety state models (`SafetyDecisionState`).
- `:core:coordination` (`core/coordination/`): Decoupled routing, context, task, resource, and freshness contracts.
- `:core:application` (`core/application/`): Use-case orchestration boundary markers.

## Public API
Each module exposes only its minimal WP-01 structural contracts and shell entry points. See each module's `README.md` for symbol-level details.

## Allowed & Forbidden Dependencies
- Pure JVM core modules (`:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`) depend ONLY on Kotlin stdlib and their explicitly permitted internal `:core:*` siblings.
- Forbidden across the repository in WP-01: `android.*` / `androidx.*` in pure core modules, network libraries, `android.permission.INTERNET`, and ML/DB/camera dependencies (`litert`, `onnxruntime`, `sherpa-onnx`, `sqlcipher`, `camerax`, `mediapipe`, `androidx.room.*`).

## Data Flow
`:app` acts as the composition root wiring `:core:application`, `:core:coordination`, `:core:domain`, `:core:contracts`, and `:core:common`. All runtime data flows remain interface-only in WP-01.

## Lifecycle/Resources
Build and CI lifecycle is governed by `./gradlew clean build check` (`gradlew.bat clean build check` on Windows) using JDK 21 and Android SDK `compileSdk = 35` / `targetSdk = 35` / `minSdk = 24`.

## Error Handling
Core boundaries communicate failures explicitly via `AppResult<T>` and typed `DomainError` subtypes rather than unchecked exception propagation.

## Testing
Run `gradlew.bat clean build check` (or `./gradlew clean build check` on Linux/CI) to execute unit tests, architecture/manifest/documentation guardrail tests, Android Lint, and Detekt.

## Extension/Replacement
Subsequent work packages (`WP-00` governance/traceability and `WP-02+` adapters/features) extend the repository by implementing outbound/inbound ports defined in `:core:contracts` and `:core:coordination` without violating core purity.

## Constraints
- Offline-only operation: `android.permission.INTERNET` is strictly forbidden.
- Machine-specific paths (`local.properties`) must remain gitignored.
- No boolean `isSafe` safety collapse in `:core:domain`.
