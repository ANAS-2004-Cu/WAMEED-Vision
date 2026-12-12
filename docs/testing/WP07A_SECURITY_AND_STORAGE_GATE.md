# WP-07A Security, Encryption & Local Vector Storage Device Gate (`P3-OD-06`, `P3-OD-07`)

> Host-side persistence, consent, crash recovery, fail-closed envelope encryption, and 6-store deletion invariants are verified in `:adapters:persistence` (`PersistenceAndSecurityAdapterTest`) and `:app` (`PersistenceAndPerceptionFaultIsolationTest`). Physical **Samsung Galaxy A23** validation remains required to close `P3-OD-06` and `P3-OD-07`.

## Open Decision Checklists

### 1. `P3-OD-07`: Encryption Implementation (`SQLCipher` + `AndroidKeyStore`)
- Verify hardware-backed `AndroidKeyStore` AES-256-GCM master wrapping key generation on physical Galaxy A23 (Android 12/13/14).
- Confirm zero plaintext DEKs, database rows, reference images, embeddings, OCR snippets, or temp caches exist anywhere in app-private storage (`adb shell run-as com.wameed.vision ...`).
- Verify fail-closed behavior after simulated Keystore key invalidation / reinstall restore: app MUST transition to `KEY_INVALIDATED_FAIL_CLOSED` and explain unrecoverable state without regenerating a silent blank key.
- Benchmark `SQLCipher` cold-open + encrypted write throughput under concurrent live perception on Galaxy A23 when promoted.

### 2. `P3-OD-06`: Local Vector Backend (`BoundedLocalVectorIndexAdapter` vs SQLite Vector Extension)
- Benchmark search latency and peak PSS across realistic consented object/people/place counts (100, 500, 2,000 vectors) on Galaxy A23.
- Verify crash recovery + migration + 6-store coordinated deletion (`STRUCTURED_DB`, `REFERENCE_IMAGES`, `EMBEDDINGS_STORE`, `VECTOR_INDEX`, `CACHES`, `TEMP_FILES`) leaves zero queryable artifacts or marks `DELETION_INCOMPLETE` quarantine cleanly.
- Verify `PEOPLE_MEMORY` embeddings remain strictly segregated from `OBJECT_MEMORY` and `PLACE_MEMORY` (`FR-027`).
