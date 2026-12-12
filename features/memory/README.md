# `:features:memory`

Pure Kotlin JVM Object Memory, hybrid multi-channel retrieval, consent-gated closed-set People Memory, and incremental Place Memory (`FR-019..037`, `SC-05..09`, `AT-03..05`, `P2-INT-004`, `P2-INT-015`, `P2-INT-020`, `P2-INT-022`).

## Purpose & Ownership
Owns personal object registration and multi-channel hybrid retrieval (`DefaultObjectMemoryService`, `HybridObjectQueryPlanner`), consent-gated closed-set person recognition with immediate revocation cancellation (`ConsentGatedPeopleMemoryService`), and incremental place exploration and recognition (`DefaultPlaceMemoryService`).

## Structure
- `src/main/kotlin/com/wameed/vision/features/memory/MemoryPayloadCodec.kt`
- `src/main/kotlin/com/wameed/vision/features/memory/HybridObjectQueryPlanner.kt`
- `src/main/kotlin/com/wameed/vision/features/memory/DefaultObjectMemoryService.kt`
- `src/main/kotlin/com/wameed/vision/features/memory/ConsentGatedPeopleMemoryService.kt`
- `src/main/kotlin/com/wameed/vision/features/memory/DefaultPlaceMemoryService.kt`

## Public API
- `DefaultObjectMemoryService`, `HybridObjectQueryPlanner`, `ObjectMemoryCollaborators`
- `ConsentGatedPeopleMemoryService`, `PeopleMemoryCollaborators`
- `DefaultPlaceMemoryService`, `PlaceMemoryCollaborators`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, Kotlin stdlib, `kotlinx-coroutines-core`, JUnit 5 & `:core:common` test fixtures (test only).
- **Forbidden**: `:features:perception`, `:features:spatial-safety`, `:features:voice`, `:adapters:*`, `android.*`, `androidx.*`, Room/SQLCipher/ONNX/LiteRT concrete classes.

## Data Flow
Routes consent checks, encrypted storage, and domain-isolated embeddings (`OBJECT_MEMORY`, `PEOPLE_MEMORY`, `PLACE_MEMORY`) strictly through `:core:contracts.persistence` ports; evaluates multi-channel calibrated scores (`VISUAL`, `SEMANTIC`, `COLOR`, `OCR`, `ATTRIBUTES`, `LOCATION_CONTEXT`) with hard-negative abstention; emits `memory.*.match.evaluated` envelopes via `EventRouter`.

## Lifecycle/Resources
Tracks active people-recognition operations in memory and immediately cancels/discards in-flight results upon `ConsentRegistryPort.revocationEvents()` (`P2-INT-020`). All deletions delegate atomically through `CoordinatedDeletionPort` (`P2-INT-015`, `P2-INT-021`).

## Error Handling
Missing/revoked consent returns `PERMISSION_ERROR`; low-confidence probes, unregistered hard negatives, and ambiguous multi-candidate matches abstain cleanly (`NO_MATCH`, `MULTIPLE_MATCHES`, `INSUFFICIENT_EVIDENCE`) without fabricating ownership or identity.

## Testing
JUnit 5 suites in `MemoryFeaturesTest` verify known-item vs unregistered hard-negative separation (`P2-INT-022`, `AT-03`), live scene-change last-seen fallback (`P2-INT-004`, `FR-023..024`), mid-recognition consent revocation (`P2-INT-020`), 6-store person deletion (`P2-INT-015`, `FR-030`), closed-set stranger rejection (`AT-04`), and multi-lighting/incremental place memory (`AT-05`, `SC-08..09`).

## Extension/Replacement
Storage (`LocalMemoryPersistencePort`, `LocalVectorIndexPort`) and future visual/face embedding extractors swap cleanly at `:app` without altering feature code (`ADR-005`, `P3-OD-03`).

## Constraints
- Pure Kotlin JVM only; zero `android.*`/`androidx.*` imports.
- Zero `MobileCLIP2-S0` candidate ranking (`Phase 3`, Sec. 4.4).
- Never treats `lastSeenObservation` as confirmed current presence (`FR-024`, `SC-06`).
