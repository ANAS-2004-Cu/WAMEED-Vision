# Security & Privacy Policy — WAMEED-Vision

WAMEED-Vision processes sensitive real-world camera frames, audio streams, spatial maps, personal objects, and consented people data for blind and low-vision users. Security and privacy controls are enforced by architecture rather than convention.

## 1. Offline-First Core

- **No network permissions**: `:app` MUST NOT declare `android.permission.INTERNET` or include HTTP/RPC/telemetry network SDKs.
- **No cloud exfiltration**: All perception, spatial reasoning, ASR/VAD/TTS, memory retrieval, navigation, and agent orchestration execute locally on-device.
- **Airplane-mode resilience**: Core functionality MUST operate fully in Airplane Mode (`FR-060`, `P2-INT-013`).

## 2. Local-at-Rest Encryption Policy

- All sensitive persisted data (user profiles, object references, consented people records, embeddings, spatial maps, and derived metadata) MUST be encrypted locally at rest (`FR-054`, `P3-OD-07`).
- Cryptographic keys are managed via **Android Keystore**-backed key material and **SQLCipher for Android** (plus encrypted local file/cache storage once `:adapters:persistence` is implemented in `WP-07A`).
- Backup and device-transfer extraction of sensitive app data is explicitly disabled (`android:allowBackup="false"`, restrictive `data_extraction_rules.xml` and `backup_rules.xml`).

## 3. People Memory Consent & Isolation

- **Explicit revocable consent (`FR-026`, `ADR-014`)**: Face embeddings and person records MUST NOT be created or retained without explicit, auditable user consent.
- **Revocation during active processing (`P2-INT-020`)**: Revoking consent MUST immediately halt active matching/enrollment and prevent late results from leaking identity attributions.
- **Closed-set recognition only (`FR-028`, `FR-029`)**: Identity attribution is strictly limited to consented registered profiles and MUST be rejected when confidence is insufficient.
- **Strict isolation (`FR-027`, `FR-031`, `FR-053`)**: Face embeddings are isolated from object embeddings, and people data is strictly isolated across user profiles/accounts.

## 4. Coordinated Multi-Store Deletion Rules

- Deleting a registered person or personal item (`FR-025`, `FR-030`, `P2-INT-015`, `P2-INT-021`) MUST execute coordinated deletion across **all** stores:
  1. Relational database records
  2. Reference image / media files
  3. Extracted embeddings
  4. Vector / retrieval indices
  5. Derived in-memory and disk caches
- **Fail-explicitly (`DELETION_INCOMPLETE`)**: If deletion fails in any single store, the system MUST NOT report clean deletion; it MUST surface `DELETION_INCOMPLETE`, preserve an audit/retry state, and block silent resurrection of orphaned derived artifacts.

## 5. Logging & Telemetry Prohibitions

- **NEVER log** raw camera frames, raw audio buffers, face/object embeddings, OCR transcripts of private documents, or user PII (`names`, `profiles`, `locations`, `face crops`) to Logcat, crash files, or disk diagnostics.
- Diagnostic logs may record only opaque correlation IDs, monotonic timestamps, bounded latency/memory metrics, and typed error codes (`DomainError.code`).

## 6. Model & Artifact Integrity

- Local ML model binaries and manifests are governed by SHA-256 verification and pinning rules (`P3-OD-13`) defined in [`docs/model-registry/MANIFEST_SCHEMA.md`](docs/model-registry/MANIFEST_SCHEMA.md).

## 7. Licensing Note

Project distribution licensing remains open under Release Gate **`P3-OD-11`**; no `LICENSE` file is committed until commercial/model/data licensing review is closed.
