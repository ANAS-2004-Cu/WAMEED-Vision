# Candidate Manifest: `mobilenetv3-hybrid-object-embedder` (Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED`)
- **Linked Open Decisions**: `P3-OD-03` (hybrid personal object retrieval benchmark), `P3-OD-01` (runtime-model pairing), `P3-OD-08` (device tier latency), `P3-OD-11` (licensing gate), `P3-OD-13` (pinned SHA-256 & SBOM)
- **Zero Bundled Weights**: No `.tflite` / `.onnx` / `.bin` artifacts are committed in WP-07B.

```json
{
  "model_id": "memory.object.mobilenetv3-hybrid-embedder",
  "service": "IMAGE_EMBEDDING",
  "role": "LIGHTWEIGHT_VISUAL_CHANNEL_BASELINE",
  "runtime": "LITERT",
  "execution_provider": "CPU",
  "version": "research-candidate-unpinned",
  "sha256": "PENDING_BENCHMARK_ARTIFACT_HASH",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "Apache-2.0 (Model baseline; P3-OD-11 commercial gate OPEN)",
  "excluded_alternatives": [
    {
      "model": "MobileCLIP2-S0",
      "reason": "EXCLUDED from commercial candidate ranking due to non-commercial research license restriction (Phase 3, Sec. 4.4)."
    }
  ],
  "input_spec": {
    "width": 224,
    "height": 224,
    "color_order": "RGB",
    "normalization": "0_TO_1_STANDARDIZED"
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 4.4 & `P3-OD-03`)
1. Lightweight ImageNet-pretrained `MobileNetV3`/`MediaPipe` embeddings are a baseline visual similarity signal only and **cannot** alone prove instance-level personal ownership (`FR-021`, `AT-03`).
2. Product retrieval must fuse normalized multi-channel evidence (multiple registered object views, color/attribute descriptors, OCR text hints when present, location context recency, and hard-negative abstention thresholds — `P2-INT-022`).
3. `MobileCLIP2-S0` is explicitly excluded from commercial candidate ranking.
