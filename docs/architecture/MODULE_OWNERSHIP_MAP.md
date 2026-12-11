# Module Ownership Map — WAMEED-Vision

This document defines all **16 logical ownership boundaries** established in `Phase 1 Architecture v1.2` and `Phase 4 Implementation Blueprint v1.1`, their allowed and forbidden dependencies, and their mapping to the current `WP-01` 6-module Gradle layout.

> **Open Decision Note**: `Gradle Module Count` (whether future logical boundaries become separate Gradle submodules or packages inside bounded modules beyond the initial 6 WP-01 modules) remains **explicitly open** in [`docs/implementation/OPEN_DECISIONS.md`](../implementation/OPEN_DECISIONS.md) until their corresponding Work Packages (`WP-02+`) are planned.

## 1. The 16 Logical Ownership Boundaries

| # | Logical Boundary | Owns | Must NOT Own | WP-01 Physical Mapping |
|---|------------------|------|--------------|------------------------|
| 1 | `:app` | Composition Root, dependency wiring, app startup | Business logic, inference, repositories | Gradle `:app` |
| 2 | `:core:common` | Pure primitives, time/ID/result/error abstractions | Android APIs or feature logic | Gradle `:core:common` |
| 3 | `:core:contracts` | Typed public contracts, event schemas, ports | Adapter implementations | Gradle `:core:contracts` |
| 4 | `:core:domain` | Kotlin-only domain models and invariants | Room/Android/Runtime types | Gradle `:core:domain` |
| 5 | `:core:coordination` | Event routing, context, task/resource coordination abstractions | Direct feature decisions | Gradle `:core:coordination` |
| 6 | `:core:application` | Use cases and application orchestration | Direct runtime/DB/Camera implementation | Gradle `:core:application` |
| 7 | `:features:perception` | Detection, tracking, scene, OCR orchestration | Camera or persistence internals | Deferred (`WP-05`) |
| 8 | `:features:spatial-safety` | Spatial reasoning, depth/walkable gating, hazard evidence, Safety Supervisor | Agent/LLM authority | Deferred (`WP-05`) |
| 9 | `:features:voice` | ASR/VAD/TTS/dialogue/speech policy abstractions & orchestration | Unbounded always-on mic | Deferred (`WP-06`) |
| 10 | `:features:memory` | Object/people/place memory use cases & retrieval policy | Adapter-specific DB/vector implementation | Deferred (`WP-07A`/`WP-07B`) |
| 11 | `:features:navigation` | Localization, landmarks, map & guidance use cases | Unvalidated metric/path safety claims | Deferred (`WP-08`) |
| 12 | `:features:agent` | Intent, tool registry, planning, validation & orchestration | Direct DB/runtime/camera/Safety access | Deferred (`WP-09`) |
| 13 | `:adapters:android` | CameraX/audio/sensor/permission/lifecycle implementations | Feature business logic | Deferred (`WP-03`/`WP-04`) |
| 14 | `:adapters:ai-runtime` | LiteRT/ONNX/sherpa runtime adapters, model registry/loading/buffer bridges | Product decisions or Agent authority | Deferred (`WP-04`+) |
| 15 | `:adapters:persistence` | Room/SQLite/encryption/files/vector-store adapter implementations | Feature orchestration | Deferred (`WP-07A`) |
| 16 | `:presentation` | UI, accessibility surfaces, ViewModels | Inference or domain policy | Deferred (`WP-03`+; placeholder shell in `:app` for `WP-01`) |

## 2. Allowed & Forbidden Dependency Matrix

| Boundary | Allowed Dependencies | Forbidden Dependencies |
|----------|----------------------|------------------------|
| `:app` | `:core:*`, `:features:*`, `:adapters:*`, `:presentation`, Android/DI shell | Business logic, direct SQL/ML tensor math |
| `:core:common` | Kotlin stdlib only | Any internal module, `android.*`, `androidx.*`, runtime/DB libs |
| `:core:contracts` | `:core:common` | `:core:domain`, `:core:coordination`, `:core:application`, `:features:*`, `:adapters:*`, `android.*`, `androidx.*` |
| `:core:domain` | `:core:common` | `:core:contracts`, `:core:coordination`, `:core:application`, `:features:*`, `:adapters:*`, `android.*`, `androidx.*`, Room/Runtime |
| `:core:coordination` | `:core:common`, `:core:contracts`, `:core:domain` | `:core:application`, `:features:*`, `:adapters:*`, `android.*`, `androidx.*` |
| `:core:application` | `:core:common`, `:core:domain`, `:core:coordination` | Direct `:core:contracts` transport leakage, `:features:*`, `:adapters:*`, `android.*`, `androidx.*` |
| `:features:perception` | `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application` | `:adapters:*`, `:features:agent`, CameraX/Room/LiteRT/ONNX concrete APIs |
| `:features:spatial-safety` | `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application` | `:features:agent`, `:adapters:*`, LLM/Agent authority |
| `:features:voice` | `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application` | `:adapters:*`, raw AudioRecord/AudioTrack concrete APIs |
| `:features:memory` | `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application` | `:adapters:persistence`, `:adapters:ai-runtime`, Room/SQLCipher/ONNX concrete APIs |
| `:features:navigation` | `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application` | `:adapters:*`, unvalidated path safety claims |
| `:features:agent` | `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application` (via tool ports) | `:adapters:*`, direct DB, direct runtime, direct camera, or Safety Supervisor internals |
| `:adapters:android` | `:core:common`, `:core:contracts`, `:core:coordination`, Android SDK / CameraX / Sensors | `:features:*`, `:adapters:persistence` business orchestration |
| `:adapters:ai-runtime` | `:core:common`, `:core:contracts`, `:core:coordination`, LiteRT / ONNX Runtime / sherpa-onnx | `:features:*`, product policy, Agent authority |
| `:adapters:persistence` | `:core:common`, `:core:contracts`, `:core:domain` (mappers only), Room / SQLCipher / Keystore | `:features:*`, `:features:agent`, business orchestration |
| `:presentation` | `:core:common`, `:core:domain`, `:core:application`, `:core:contracts` (read-only UI projections), Android UI/TalkBack | `:adapters:*`, inference runtimes, domain policy rules |

## 3. Architectural Enforcement (`WP-01` + `P2-INT-023`)

- In `WP-01`, `ArchitectureGuardrailTest` enforces the exact dependency graph of the 6 active Gradle modules (`:app`, `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`), zero dependency cycles, and zero `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, or `androidx.room.*` imports in pure core modules.
- When additional logical boundaries are introduced in `WP-02+`, boundary tests will extend `P2-INT-023` to verify zero Feature-to-Adapter imports and zero Android/Runtime/Room type leakage in Public APIs.
