# Candidate Manifest: `whisper-tiny-multilingual-sherpa` (Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED`)
- **Linked Open Decisions**: `P3-OD-04` (Egyptian ASR & VAD benchmark on noisy/code-switched speech), `P3-OD-01` (sherpa-onnx CPU pairing), `P3-OD-08` (device tier latency), `P3-OD-11` (licensing gate), `P3-OD-13` (pinned SHA-256 & SBOM)
- **Zero Bundled Weights**: No `.onnx` / `.bin` artifacts are committed in WP-06.

```json
{
  "model_id": "voice.asr.whisper-tiny-multilingual-sherpa",
  "service": "ASR",
  "role": "PRIMARY_CANDIDATE",
  "runtime": "SHERPA_ONNX",
  "execution_provider": "CPU",
  "version": "research-candidate-unpinned",
  "sha256": "PENDING_BENCHMARK_ARTIFACT_HASH",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "MIT (Model weights/code; P3-OD-11 commercial gate OPEN)",
  "comparison_alternatives": [
    "Whisper Base Multilingual (int8 via sherpa-onnx, accuracy vs latency trade-off on Galaxy A23)",
    "QwenCleo-ASR 1.7B (Quality reference ONLY — not viable as A23 primary due to RAM/compute)"
  ],
  "input_spec": {
    "sample_rate_hz": 16000,
    "channels": 1,
    "languages": ["ar-EG", "ar", "en", "code-switch-ar-en"]
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 6 & `P3-OD-04`)
1. Must separate constrained command accuracy from open-ended Egyptian Arabic / code-switch WER on physical Galaxy A23 (`FR-038`, `FR-039`, `AT-07`).
2. `QwenCleo-ASR` (1.7B) is strictly an offline benchmark quality reference, NOT a Galaxy A23 on-device primary candidate.
