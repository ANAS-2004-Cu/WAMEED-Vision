# Candidate Manifest: `voicetut-tts-egyptian-reference` (Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED` — no Egyptian offline TTS primary selected yet)
- **Linked Open Decisions**: `P3-OD-05` (Egyptian offline TTS feasibility & intelligibility), `P3-OD-08` (Galaxy A23 RAM/latency ceiling), `P3-OD-11` (XTTS-v2 CPML license restriction), `P3-OD-13`
- **Zero Bundled Weights**: No `.onnx` / `.tflite` / checkpoint weights are committed in WP-06.

```json
{
  "model_id": "voice.tts.voicetut-egyptian-reference",
  "service": "TTS",
  "role": "QUALITY_REFERENCE_ONLY",
  "runtime": "ONNX_RUNTIME",
  "execution_provider": "CPU",
  "version": "research-candidate-unpinned",
  "sha256": "PENDING_BENCHMARK_ARTIFACT_HASH",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "Reference License Check Pending (P3-OD-11 OPEN)",
  "comparison_alternatives": [
    "Android System Offline TTS (Fallback ONLY if Egyptian Arabic voice verified installed offline on device)",
    "XTTS-v2 (BLOCKED for commercial default due to Coqui CPML non-commercial license restriction; P3-OD-11)"
  ],
  "device_caveats": [
    "0.6B parameter size unproven on Samsung Galaxy A23 4GB/6GB RAM budget alongside perception/safety models",
    "Runtime MUST report TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE until verified offline on physical device"
  ]
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 6 & `P3-OD-05`)
1. **No Egyptian offline TTS model is approved at WP-06.** `OfflineTtsFallbackAdapter` reports `DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE` honestly until physical A23 verification passes.
2. `XTTS-v2` carries Coqui CPML commercial restrictions (`P3-OD-11`) and cannot ship without commercial licensing clearance.
3. Android system TTS cannot be assumed Egyptian-capable offline without physical verification on the target device.
