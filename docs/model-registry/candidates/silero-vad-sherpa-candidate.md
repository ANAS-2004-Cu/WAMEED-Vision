# Candidate Manifest: `silero-vad-sherpa` (Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED`)
- **Linked Open Decisions**: `P3-OD-04` (false activation & noisy speech onset/offset), `P3-OD-01`, `P3-OD-13`
- **Zero Bundled Weights**: No `.onnx` binary artifacts are committed in WP-06.

```json
{
  "model_id": "voice.vad.silero-vad-sherpa",
  "service": "VAD",
  "role": "PRIMARY_CANDIDATE",
  "runtime": "SHERPA_ONNX",
  "execution_provider": "CPU",
  "version": "research-candidate-unpinned",
  "sha256": "PENDING_BENCHMARK_ARTIFACT_HASH",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "MIT (P3-OD-11 release review OPEN)",
  "input_spec": {
    "sample_rate_hz": 16000,
    "frame_window_ms": 32,
    "activation_policy": "EXPLICIT_PUSH_TO_TALK_OR_TRIGGER_ONLY"
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 6)
1. Must be triggered after explicit user activation (`Push-to-Talk` / `EXPLICIT_VOICE_TRIGGER`), never always-on background recording.
2. Must measure false activation rate under Egyptian urban street noise (`AT-07`).
