# Candidate Manifest: `depth-anything-v2-small` (Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED`)
- **Linked Open Decisions**: `P3-OD-02` (depth & walkable calibration), `P3-OD-01` (runtime pairing), `P3-OD-09` (latency/memory bounds), `P3-OD-14` (camera placement/tilt calibration)
- **Zero Bundled Weights**: No `.tflite` / `.onnx` binary artifacts are committed in WP-05.

```json
{
  "model_id": "spatial.depth.depth_anything_v2_small",
  "service": "depth",
  "role": "PRIMARY",
  "runtime": "ONNX_RUNTIME",
  "execution_provider": "CPU",
  "version": "research-candidate-unpinned",
  "sha256": "PENDING_BENCHMARK_ARTIFACT_HASH",
  "promotion_stage": "CANDIDATE",
  "depth_estimate_type": "RELATIVE_DEPTH",
  "metric_meters_exposed": false,
  "license_spdx_or_ref": "Apache-2.0 (verify upstream checkpoint weights before P3-OD-11 closure)",
  "comparison_alternatives": [
    "FastDepth (Fallback 1 lightweight relative depth)",
    "Monocular bbox/ground heuristic (Fallback 2 zero-extra-model safety baseline)"
  ],
  "input_spec": {
    "tensor_format": "RGB float32 normalized",
    "coordinate_frame": "IMAGE_FRAME"
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 4 & `P3-OD-02`)
1. Produces **`RELATIVE_DEPTH` only** — MUST NEVER expose metric distance in meters without verified calibration (`AT-02`).
2. Remains optional/cadenced under `FR-063` / `FR-064` and is NOT assumed to run at full camera frame rate on Galaxy A23.
3. No ARCore Depth API availability is assumed on Galaxy A23 (`P3-OD-02`).
