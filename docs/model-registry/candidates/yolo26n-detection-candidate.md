# Candidate Manifest: `yolo26n-detection` (Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED`)
- **Linked Open Decisions**: `P3-OD-01` (runtime pairing), `P3-OD-08` (device tiers), `P3-OD-09` (empirical thresholds), `P3-OD-11` (commercial licensing release gate), `P3-OD-13` (pinned SHA-256 & SBOM)
- **Zero Bundled Weights**: No `.tflite` / `.onnx` binary artifacts are committed in WP-05.

```json
{
  "model_id": "perception.detector.yolo26n",
  "service": "detection",
  "role": "PRIMARY",
  "runtime": "LITERT",
  "execution_provider": "CPU",
  "version": "research-candidate-unpinned",
  "sha256": "PENDING_BENCHMARK_ARTIFACT_HASH",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "AGPL-3.0 / Enterprise (P3-OD-11 Release Gate OPEN)",
  "comparison_alternatives": [
    "YOLOv8n (Fallback / Benchmark Baseline)",
    "YOLOv10n (Apache-2.0 / License Comparison)",
    "SSD-MobileNetV2 (Permissive Fallback Track)"
  ],
  "input_spec": {
    "tensor_format": "RGB float32 [1, 320, 320, 3] normalized 0..1",
    "coordinate_frame": "IMAGE_FRAME"
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 4 & 13)
1. Must be benchmarked on **Samsung Galaxy A23 (CPU baseline)** against `YOLOv8n`, `YOLOv10n`, and `SSD-MobileNet` before moving beyond `CANDIDATE`.
2. Commercial distribution requires explicit `P3-OD-11` legal clearance (or fallback to permissive Apache-2.0 candidate).
