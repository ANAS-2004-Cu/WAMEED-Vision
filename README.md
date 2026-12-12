# WAMEED-Vision (`com.wameed.vision`)

Offline-first, on-device assistive vision system for blind and low-vision users, built on a strict **16-module Modular Monolith (`ADR-016`)** with deterministic safety invariants, offline encrypted storage, hybrid memory retrieval, safety-gated indoor navigation, and least-privilege agent orchestration.

## Purpose & Ownership
`WAMEED-Vision` provides an entirely local, privacy-preserving Android assistive system targeting **Samsung Galaxy A23 (`Snapdragon 680`, API 24–35)** with locked toolchain governance (`Gradle 8.9`, `AGP 8.7.3`, `Kotlin 2.0.21`, `JDK 21`), `Detekt` + Android `Lint`, and automated boundary/traceability verification.

## Structure
All **16 Gradle modules** (`ADR-016` / [`MODULE_OWNERSHIP_MAP.md`](docs/architecture/MODULE_OWNERSHIP_MAP.md)):
- `:app` (`app/`): Composition root (`WameedApplication`), `LivePipelineRuntimeBridge`, 3-screen OLED dark `MainActivity` + `BoundingBoxOverlayView`, build-time `:app:provisionOfflineModels` (`SHA-256`), offline manifest (`tools:node="remove"` stripping transitive `INTERNET`).
- `:presentation` (`presentation/`): Interactive UI modes & 3-screen tabs (`LIVE_VISION`, `OLED_BLACK_SAVER`, `SYSTEM_CONSOLE`), `DetectedBoxUiModel`, `SystemConsoleTelemetry`, voice tab switching, RTL/LTR state, and `ExecutionSystemActivityConsole`.
- `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`: Pure-Kotlin JVM contracts, event schemas, domain safety invariants, task/buffer/resource coordination, and application orchestrators.
- `:features:perception`, `:features:spatial-safety`, `:features:voice`, `:features:memory`, `:features:navigation`, `:features:agent`: Six isolated pure-Kotlin JVM feature modules with zero cross-feature or feature-to-adapter imports.
- `:adapters:android`, `:adapters:ai-runtime`, `:adapters:persistence`: Replaceable Android platform (`CameraX`, `AudioRecord`, `SensorManager`, `TextToSpeech`, offline `SpeechRecognizer`), `LiteRT` + `ML Kit` offline OCR + model residency/SHA-256 verification, and fail-closed encrypted local storage adapters.

See [`SYSTEM_CATALOG.md`](docs/architecture/SYSTEM_CATALOG.md) for full module-by-module symbol details and [`MODEL_LIFECYCLE_AND_SWAP_GUIDE.md`](docs/model-registry/MODEL_LIFECYCLE_AND_SWAP_GUIDE.md) for model training, quantization, SHA-256 pinning, swapping, and rollback instructions.

## Public API
Each module exposes only typed port interfaces (`:core:contracts`), immutable domain models (`:core:domain`), pure-common application orchestrators (`:core:application`), and UI projections (`:presentation`). See each module's `README.md` for symbol-level details.

## Allowed & Forbidden Dependencies
- Pure-JVM modules (`:core:*`, `:features:*`) allow ONLY Kotlin stdlib, Coroutines (where specified), and permitted inward `:core:*` modules.
- `:presentation` allows ONLY `:core:common`, `:core:domain`, `:core:application`, and AndroidX UI/Lifecycle libraries.
- Forbidden everywhere: `android.permission.INTERNET`, network/cloud clients, cross-feature imports, Feature-to-Adapter imports, raw platform/native handle leaks (`ImageProxy`, `HardwareBuffer`, `OrtSession`, `SQLiteDatabase`), hidden Chain-of-Thought rendering, and `isSafe: Boolean`.

## Data Flow
1. Platform gateways (`CameraX`, `AudioRecord`, `SensorManager`) register bounded latest-frame leases (`BufferLeaseManager`).
2. `LivePerceptionPipeline -> DefaultSpatialReasoningService -> DefaultSafetySupervisor` evaluates hazards independently of Agent/LLM and preempts non-critical speech (`PrioritySpeechPolicyDispatcher`).
3. `VoiceInteractionPipeline`, `Object/People/Place` memory services, and `SafetyGatedNavigationService` coordinate through `ContextStore` and `TaskCoordinator`.
4. `HybridAgentOrchestrator` decomposes user requests through 9 least-privilege components (`PermissionGate`, `ToolRegistry`, `BoundedAgentToolExecutor`, `GroundedResponseComposer`) without bypassing Safety Supervisor.

## Lifecycle/Resources
Build and verification run completely offline (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 24`, JDK 21) enforcing the `800 MB` RAM target (`1000 MB` sustained margin / `1024 MB` hard ceiling via `ADR-012`), zero cold-start model preloading, and cold process-death epoch invalidation (`P2-INT-016`).

## Error Handling
Every module returns typed `AppResult<T>` / `OperationOutcome<T>` with categorized `DomainError`s (`INPUT_ERROR`, `PERMISSION_ERROR`, `RESOURCE_ERROR`, `RUNTIME_ERROR`, `TIMEOUT`, `DATA_ERROR`, `INTERNAL_ERROR`), isolating storage, TTS, runtime, and tool failures without crashing or dropping safety monitoring.

## Testing
Run full offline verification on Windows PowerShell:
```powershell
$env:JAVA_HOME = "C:\Users\ansla\.jdks\jbr-21.0.11"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat clean build check --offline "-Pkotlin.compiler.execution.strategy=in-process"
```
This executes Detekt (`maxIssues: 0`), Android Lint, architecture & traceability guardrails, and the full host/Robolectric unit and E2E test suites across all 16 modules.

In CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)), pull requests to `main` run read-only verification, while every `push` to `main` additionally packages `app-debug.apk` as a uniquely named artifact and publishes a **GitHub Pre-release** (`--prerelease`). Production releases remain gated on [`RELEASE_READINESS_AND_DEVICE_GATES.md`](docs/testing/RELEASE_READINESS_AND_DEVICE_GATES.md) (`P3-OD-01..P3-OD-14`).

## Extension/Replacement
- **Models & Runtimes**: Implement `ServiceRuntimeAdapter` in `:adapters:ai-runtime` and follow [`MODEL_LIFECYCLE_AND_SWAP_GUIDE.md`](docs/model-registry/MODEL_LIFECYCLE_AND_SWAP_GUIDE.md).
- **Persistence & Vectors**: Swap `LocalMemoryPersistencePort` or `LocalVectorIndexPort` behind `:adapters:persistence` (`P3-OD-06`, `P3-OD-07`).
- **Governance Documents**: [`SBOM_BASELINE.md`](docs/security-privacy/SBOM_BASELINE.md) | [`RELEASE_READINESS_AND_DEVICE_GATES.md`](docs/testing/RELEASE_READINESS_AND_DEVICE_GATES.md).

## Constraints
- Offline-only operation (`android.permission.INTERNET` strictly absent).
- Machine-specific `local.properties` and binary ML weights (`.tflite`, `.onnx`, `.bin`, `.gguf`) must never be committed.
- Open physical **Samsung Galaxy A23** hardware & licensing release gates (`P3-OD-01..P3-OD-14`) remain explicitly documented as pending in [`RELEASE_READINESS_AND_DEVICE_GATES.md`](docs/testing/RELEASE_READINESS_AND_DEVICE_GATES.md) and [`traceability.csv`](docs/testing/traceability.csv) (`HOST_VERIFIED_DEVICE_PENDING`).
