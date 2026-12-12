# Candidate Manifest: `efficientdet-lite0-detection` (Host-Bundled Offline Research Candidate)

- **Promotion Status**: `CANDIDATE` (Strictly NOT `APPROVED_FOR_PRODUCT_USE` or `RELEASE_CLEARED`)
- **Linked Open Decisions**: `P3-OD-01` (runtime pairing), `P3-OD-08` (device tiers), `P3-OD-09` (empirical thresholds), `P3-OD-11` (commercial licensing release gate), `P3-OD-13` (pinned SHA-256 & SBOM)
- **Git Binary Weight Policy**: Binary `.tflite` weights are excluded from Git via `.gitignore` (`.gradle/wameed-models/` and `app/src/main/assets/models/`) and provisioned at build time by `:app:provisionOfflineModels` with strict SHA-256 verification before APK packaging.

```json
{
  "model_id": "perception.detector.efficientdet_lite0",
  "service": "detection",
  "role": "FALLBACK_1",
  "runtime": "LITERT",
  "execution_provider": "CPU",
  "version": "int8-v1",
  "source_url": "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite",
  "size_bytes": 4602795,
  "sha256": "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "Apache-2.0 (MediaPipe / Google TensorFlow Model Garden)",
  "input_spec": {
    "tensor_format": "RGB uint8 [1, 320, 320, 3]",
    "coordinate_frame": "IMAGE_FRAME",
    "labels_embedded": "labels.txt (90 COCO classes)"
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 4 & 13)
1. Bundled into the APK at build time for real offline CPU (`XNNPACK`) object detection bring-up while remaining strictly in `CANDIDATE` promotion status until benchmarked and validated on physical **Samsung Galaxy A23** hardware.
2. Any SHA-256 mismatch aborts `:app:provisionOfflineModels` and causes runtime verification in `Sha256ModelIntegrityVerifier` / `LiteRtObjectDetectorAdapter` to reject the artifact.
