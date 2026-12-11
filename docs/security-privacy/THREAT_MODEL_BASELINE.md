# Threat Model Baseline — WAMEED-Vision

**Governing Authorities**: `SECURITY.md`, `ADR-007`, `ADR-013`, `ADR-014`, `P3-OD-07`, `P3-OD-13`.

## 1. Protected Assets

1. **Biometric & People Identity Data (`FR-026`–`FR-031`)**: Consented face embeddings, person labels/profiles, reference face crops, and recognition history.
2. **Personal Object & Place Memory (`FR-019`–`FR-025`, `FR-032`–`FR-037`)**: Reference object images, visual embeddings, last-seen timestamps/locations, home/indoor spatial maps, and landmarks.
3. **Live Sensor Streams & Derived Context**: Camera frames, microphone audio buffers, IMU telemetry, and OCR text readouts.
4. **Cryptographic Keys & Model Artifacts**: Android Keystore keys, SQLCipher database keys, and signed/pinned ML model manifests (`P3-OD-13`).

## 2. Trust Boundaries & Attack Surfaces

- **TB-1 (Device Network Perimeter)**: Enforced as zero-network (`no INTERNET permission`, `FR-060`). Prevents silent exfiltration over HTTP/sockets.
- **TB-2 (Local Storage & Backup Extraction)**: Enforced via SQLCipher + Android Keystore (`P3-OD-07`), encrypted file/cache storage, and `android:allowBackup="false"` + restrictive `data_extraction_rules.xml` / `backup_rules.xml`.
- **TB-3 (User Profile Isolation)**: Strict per-user partitioning (`FR-031`, `FR-053`) preventing cross-profile data or embedding leakage.
- **TB-4 (Agent / Tool Authority Boundary)**: Enforced by `ADR-013`; Agent has zero direct access to SQLite/SQLCipher, files, camera, or Safety Supervisor internals.
- **TB-5 (Native Runtime & Buffer Boundary)**: Enforced by `ADR-011` and `P2-INT-024`; prevents use-after-free or stale buffer reads during cancellation/process death.
- **TB-6 (Model Supply Chain)**: Enforced by `MANIFEST_SCHEMA.md` SHA-256 verification and pinning (`P3-OD-13`).

## 3. Consent Revocation Rules (`P2-INT-020`)

1. People registration (`FR-026`) requires explicit, revocable user consent before capturing images or computing/persisting face embeddings.
2. When consent is revoked while recognition or enrollment is active (`P2-INT-020`):
   - The active matching/enrollment task MUST receive `CANCEL_REQUESTED` immediately.
   - Any late inference result from native runtimes MUST be fenced off and discarded before reaching `ContextStore`, `Voice`, or UI.
   - Coordinated multi-store deletion MUST run immediately (`FR-030`).

## 4. Coordinated Multi-Store Deletion & `DELETION_INCOMPLETE` (`P2-INT-021`)

Deletion of a person profile or personal item MUST span all 5 persistence layers atomically/coordinately:
1. Relational database (`Room` / `SQLCipher`)
2. Local media/reference files
3. Persisted embedding blobs
4. Local vector/retrieval index (`P3-OD-06`)
5. In-memory and disk caches

**Failure Rule**:
- If **any** single store fails to confirm deletion, the operation MUST return **`DELETION_INCOMPLETE`**, persist a tamper-evident pending-purge tombstone so the item cannot be matched or surfaced again, and schedule retry/recovery rather than falsely reporting deletion success.

## 5. Logging & Forensic Hygiene

- Raw camera frames, audio PCM, face/object embeddings, and PII MUST NEVER be written to Logcat or unencrypted diagnostic logs.
- Crash/process death recovery (`P2-INT-010`, `P2-INT-016`) MUST restore confirmed durable state only and reject stale handles.
