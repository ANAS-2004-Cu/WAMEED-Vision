# ADR-015: Verified WP-01 Toolchain Lock & Initial 6-Module Gradle Layout

- **Status**: `Approved`
- **Baseline Authority**: `Phase 4 Implementation Blueprint v1.1` (Verified in `WP-01`, commit `08092a5`)

## Context
`WP-01` established the reproducible build, static analysis, and architectural boundary foundation before introducing any feature, ML, camera, or database dependencies.

## Decision
Lock the verified toolchain in `gradle/libs.versions.toml` and `gradle/wrapper/gradle-wrapper.properties`:
- **Gradle**: `8.9`
- **JDK**: `21` (`sourceCompatibility` / `targetCompatibility` / `jvmTarget = 21`)
- **AGP**: `8.7.3`
- **Kotlin**: `2.0.21`
- **KSP**: `2.0.21-1.0.28`
- **Android SDK**: `compileSdk = 35`, `targetSdk = 35`, candidate `minSdk = 24`
- **Static Analysis**: Detekt `1.23.7` (`maxIssues: 0`) + Android Lint (`abortOnError = true`, `warningsAsErrors = true`, version-nag checks `AndroidGradlePluginVersion` and `GradleDependency` disabled for locked WP-01 pins)
- **Included Build Logic**: `build-logic/convention-plugins` (`wameed.kotlin.jvm`, `wameed.android.application`)

Lock the initial **6 Gradle modules** for Gate G0:
1. `:app` (`com.wameed.vision`, composition root shell only)
2. `:core:common` (pure Kotlin JVM)
3. `:core:contracts` (pure Kotlin JVM, depends only on `:core:common`)
4. `:core:domain` (pure Kotlin JVM, depends only on `:core:common`)
5. `:core:coordination` (pure Kotlin JVM, depends only on `:core:common`, `:core:contracts`, `:core:domain`)
6. `:core:application` (pure Kotlin JVM, depends only on `:core:common`, `:core:domain`, `:core:coordination`)

## Consequences
- All 6 initial modules compile, pass Detekt/Lint, and pass automated dependency, manifest (`no INTERNET`), and `README.md` guardrails under `./gradlew clean build check`.
- Expanding beyond these 6 Gradle modules to realize the remaining 10 logical boundaries in `MODULE_OWNERSHIP_MAP.md` remains an explicitly tracked open decision (`Gradle Module Count` in `docs/implementation/OPEN_DECISIONS.md`) deferred to `WP-02+`.
