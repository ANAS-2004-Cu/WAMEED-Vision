# Software Bill of Materials (SBOM) Baseline — WAMEED Vision

- **Work Package**: `WP-10` (`Gate G6`)
- **Offline Build Verification**: Verified with `--offline` against local Gradle cache (`Gradle 8.9`, `JDK 21`).
- **Network Access Policy**: `android.permission.INTERNET` is strictly **ABSENT** across all 5 manifests (`:app`, `:presentation`, `:adapters:android`, `:adapters:ai-runtime`, `:adapters:persistence`).
- **Binary ML Weights Policy**: **Zero** `.tflite`, `.onnx`, `.bin`, or `.gguf` files are bundled in Git.

## 1. Build Toolchain & Static Analysis (`gradle/libs.versions.toml`)

| Component | Artifact / Coordinate | Pinned Version | License | Verification / Notes |
|---|---|---|---|---|
| Gradle Wrapper | `gradle` | `8.9` | Apache-2.0 | Verified offline (`--offline`) |
| Android Gradle Plugin | `com.android.tools.build:gradle` | `8.7.3` | Apache-2.0 | Applied via convention plugins |
| Kotlin & KSP | `org.jetbrains.kotlin:kotlin-gradle-plugin`, `com.google.devtools.ksp` | `2.0.21`, `2.0.21-1.0.28` | Apache-2.0 | Pure-JVM & Android targets |
| Detekt | `io.gitlab.arturbosch.detekt:detekt-gradle-plugin` | `1.23.7` | Apache-2.0 | `maxIssues: 0` enforced |
| Android Lint | AGP `8.7.3` Lint | `compileSdk = 35` | Apache-2.0 | `abortOnError` clean |

## 2. Runtime & AndroidX Dependencies (`gradle/libs.versions.toml`)

| Library | Coordinate | Pinned Version | License | Module Scope |
|---|---|---|---|---|
| Kotlin Coroutines Core | `org.jetbrains.kotlinx:kotlinx-coroutines-core` | `1.9.0` | Apache-2.0 | `:core:coordination`, `:features:*`, `:adapters:*`, `:presentation` |
| Kotlin Coroutines Android | `org.jetbrains.kotlinx:kotlinx-coroutines-android` | `1.9.0` | Apache-2.0 | `:adapters:*`, `:presentation` |
| AndroidX Core KTX | `androidx.core:core-ktx` | `1.15.0` | Apache-2.0 | `:app`, `:presentation`, `:adapters:*` |
| AndroidX Activity | `androidx.activity:activity` | `1.9.3` | Apache-2.0 | `:app` |
| AndroidX CameraX | `androidx.camera:camera-{core,camera2,lifecycle}` | `1.4.1` | Apache-2.0 | `:adapters:android` only |
| AndroidX Lifecycle | `androidx.lifecycle:lifecycle-{common,runtime-ktx}` | `2.8.7` | Apache-2.0 | `:adapters:*`, `:presentation` |

## 3. Test-Only Dependencies

| Library | Coordinate | Pinned Version | License |
|---|---|---|---|
| JUnit Jupiter (5) | `org.junit.jupiter:junit-jupiter-{api,engine,params}` | `5.8.2` | EPL-2.0 |
| JUnit 4 | `junit:junit` | `4.13.2` | EPL-1.0 |
| Robolectric | `org.robolectric:robolectric` | `4.14.1` | MIT |
| AndroidX Test Core | `androidx.test:core` | `1.6.1` | Apache-2.0 |
| Coroutines Test | `org.jetbrains.kotlinx:kotlinx-coroutines-test` | `1.9.0` | Apache-2.0 |

## 4. Deferred Supply-Chain & Licensing Release Gates (`OPEN`)
- **`P3-OD-06` (Vector Backend Selection)**: Production ANN index library replacement benchmark remains open behind `LocalVectorIndexPort`.
- **`P3-OD-07` (SQLCipher Integration)**: Production SQLCipher AAR + Android Keystore device verification remains gated behind `LocalMemoryPersistencePort` / `EncryptionKeyProviderPort`.
- **`P3-OD-11` (Third-Party Model & Project Licensing Gate)**: Distribution `LICENSE` file creation and final commercial licensing sign-off for all promoted ML models remain explicitly open; `MobileCLIP2-S0` and `XTTS-v2` (CPML) are barred from commercial candidate lists.
