# `:adapters:persistence`

Offline encrypted local-first storage, Keystore envelope encryption, consent registry, atomic crash recovery, bounded vector index, and 6-store coordinated deletion adapter (`FR-019..032`, `FR-053..055`, `FR-060`, `ADR-005`, `ADR-007`, `ADR-014`).

## Purpose & Ownership
Implements `:core:contracts.persistence` ports (`EncryptionKeyProviderPort`, `ConsentRegistryPort`, `LocalMemoryPersistencePort`, `CoordinatedDeletionPort`, `LocalVectorIndexPort`) while encapsulating all Keystore, filesystem, serialization, and vector index mechanics away from core and feature modules.

## Structure
- `src/main/kotlin/com/wameed/vision/adapters/persistence/AndroidKeystoreEnvelopeCipher.kt`
- `src/main/kotlin/com/wameed/vision/adapters/persistence/EncryptedConsentRegistry.kt`
- `src/main/kotlin/com/wameed/vision/adapters/persistence/AtomicEncryptedFileVault.kt`
- `src/main/kotlin/com/wameed/vision/adapters/persistence/BoundedLocalVectorIndexAdapter.kt`
- `src/main/kotlin/com/wameed/vision/adapters/persistence/TransactionalLocalPersistenceAdapter.kt`

## Public API
- `AndroidKeystoreEnvelopeCipher` (implements `EncryptionKeyProviderPort`)
- `EncryptedConsentRegistry` (implements `ConsentRegistryPort`)
- `AtomicEncryptedFileVault` (encrypted atomic file staging/commit & recovery)
- `BoundedLocalVectorIndexAdapter` (implements `LocalVectorIndexPort`)
- `TransactionalLocalPersistenceAdapter` (implements `LocalMemoryPersistencePort`, `CoordinatedDeletionPort`)

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `androidx.core:core-ktx`, `kotlinx-coroutines-android`, Robolectric & `androidx.test:core` (test only).
- **Forbidden**: `:features:*`, `:adapters:android`, `:adapters:ai-runtime`, `androidx.security:security-crypto` (deprecated), `android.permission.INTERNET`, or exposing `SQLiteDatabase`/`RoomEntity`/`java.io.File`/`Context` in public member signatures.

## Data Flow
Verifies `EncryptionKeyProviderPort` readiness and active `ConsentRegistryPort` consent, encrypts payloads/blobs with AES-256-GCM wrapped keys into atomic staging folders, commits durably before emitting `memory.object.save.completed`, indexes domain-segregated embeddings in `BoundedLocalVectorIndexAdapter`, and audits all 6 `StorageStoreKind`s during deletion.

## Lifecycle/Resources
Executes `recoverOnStartup()` during process initialization to purge uncommitted staging artifacts from sudden `Process Death` (`P2-INT-010`) and loads persisted deletion quarantine state (`P2-INT-021`). Key invalidation/corruption transitions immediately fail closed without regenerating keys (`P3-OD-07`).

## Error Handling
Wraps I/O, consent denial, key invalidation, and ciphertext tampering into typed `AppResult.Failure` / `OperationOutcome` (`PERMISSION_ERROR`, `DATA_ERROR`, `RESOURCE_ERROR`) so storage failures never crash the process or interrupt live awareness (`P2-INT-012`). Partial deletion failures persist `DELETION_INCOMPLETE` quarantine blocks.

## Testing
Host-verified via JUnit 4 + Robolectric (`PersistenceAndSecurityAdapterTest`) covering `P2-INT-010` process-death atomic recovery, `P2-INT-012` backend fault isolation, `P2-INT-015`/`P2-INT-021` 6-store deletion & `DELETION_INCOMPLETE` quarantine, fail-closed key invalidation, `UserProfileId` isolation (`FR-053`), `PEOPLE_MEMORY` vs `OBJECT_MEMORY` separation (`FR-027`), and immediate consent revocation (`FR-055`). Physical Galaxy A23 `SQLCipher`/vector benchmarking remains tracked in `/docs/testing/WP07A_SECURITY_AND_STORAGE_GATE.md`.

## Extension/Replacement
Swappable per `P3-OD-06` and `P3-OD-07` once benchmarked SQLCipher + native vector backends are promoted on Galaxy A23.

## Constraints
- `compileSdk = 35`, `minSdk = 24`.
- Zero `android.permission.INTERNET` and zero cloud sync.
- `P3-OD-06` and `P3-OD-07` remain open until physical device validation.
