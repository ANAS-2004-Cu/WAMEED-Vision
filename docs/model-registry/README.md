# Model Registry & Promotion Lifecycle — WAMEED-Vision

This directory governs on-device ML model artifact selection, benchmarking, device validation, integrity verification, and release clearance (`ADR-005`, `ADR-006`, `ADR-008`, `ADR-010`, `P3-OD-01`, `P3-OD-11`, `P3-OD-13`).

## 1. Candidate Promotion Lifecycle

Every model candidate (Primary, Fallback 1, or Fallback 2 per `ADR-008`) MUST progress sequentially through the 5 promotion gates below. Skipping stages is prohibited:

```text
Candidate -> Benchmarked -> Device Validated -> Approved for Product Use -> Release Cleared
```

| Stage | Entry Criteria | Required Evidence |
|-------|----------------|-------------------|
| **1. Candidate** | Identified for a specific service (`detection`, `depth`, `walkable`, `ocr`, `asr`, `vad`, `tts`, `object_embed`, `face_embed`, `place_embed`) | Upstream source, version, input/output contract compatibility, preliminary license check |
| **2. Benchmarked** | Quantized/converted to target runtime (`LiteRT` / `ONNX Runtime` / `sherpa-onnx`) on CPU baseline (`ADR-006`) | Conversion parity report, operator coverage check, offline accuracy metrics on baseline dataset |
| **3. Device Validated** | Executed on reference **Galaxy A23** (and target tiers per `P3-OD-08`) | Measured FPS/latency, separate PSS/RSS/Native/Graphics RAM (`ADR-012`), thermal & battery stability (`AT-08`, `P2-INT-014`) |
| **4. Approved for Product Use** | Passed safety/human-factors and integration gates (`ADR-010`) | End-to-end scenario tests (`SC-*`/`AT-*`), failure/fallback verification (`P2-INT-007`), accessibility review (`P3-OD-12`) |
| **5. Release Cleared** | Passed legal/licensing and supply-chain security gates | Signed/pinned SHA-256 manifest ([`MANIFEST_SCHEMA.md`](MANIFEST_SCHEMA.md)), SBOM (`P3-OD-13`), legal/license clearance (`P3-OD-11`) |

## 2. Replacement & Fallback Policy (`ADR-005`, `ADR-008`)

- Every critical service defines a **Primary + Fallback 1 + Fallback 2** candidate track.
- Models are accessed strictly through `:adapters:ai-runtime` port implementations; swapping a model artifact or runtime MUST NOT require changes to `:core:domain` or `:features:*` business logic.
- No candidate is marked `Approved for Product Use` or `Release Cleared` in `WP-00`/`WP-01` (all runtime pairings remain open under `P3-OD-01` through `P3-OD-05`).
