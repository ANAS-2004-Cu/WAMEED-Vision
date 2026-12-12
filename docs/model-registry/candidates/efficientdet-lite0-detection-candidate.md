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
  "version": "task-metadata-v1",
  "source_url": "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite",
  "size_bytes": 4563519,
  "sha256": "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b",
  "promotion_stage": "CANDIDATE",
  "license_spdx_or_ref": "Apache-2.0 (TensorFlow Lite Model Garden / Task Library)",
  "input_spec": {
    "tensor_format": "RGB uint8 [1, 320, 320, 3]",
    "coordinate_frame": "IMAGE_FRAME",
    "outputs": "4-tensor TFLite_Detection_PostProcess (location [1,25,4], category [1,25], score [1,25], count [1])",
    "labels_embedded": "labelmap.txt (90 COCO classes)"
  }
}
```

## Mandatory Gate Notes (`Phase 3`, Sec. 4 & 13)
1. Bundled into the APK at build time with post-processed `TFLite_Detection_PostProcess` outputs (`UINT8` input) while remaining strictly in `CANDIDATE` promotion status until benchmarked and validated on physical **Samsung Galaxy A23** hardware.
2. Any SHA-256 mismatch aborts `:app:provisionOfflineModels` and causes runtime verification in `Sha256ModelIntegrityVerifier` / `LiteRtObjectDetectorAdapter` to reject the artifact.
