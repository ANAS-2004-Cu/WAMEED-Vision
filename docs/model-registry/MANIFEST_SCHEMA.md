# Model Manifest Schema — WAMEED-Vision

Every packaged or sideloaded on-device model artifact MUST be declared in a pinned manifest conforming to this schema and verified by **SHA-256** digest prior to runtime initialization (`P3-OD-13`).

## 1. Required Manifest Fields

```json
{
  "schema_version": "1.0.0",
  "manifest_id": "string (unique manifest identifier)",
  "generated_at_utc": "ISO-8601 timestamp",
  "models": [
    {
      "model_id": "string (stable logical ID, e.g. perception.detector.primary)",
      "service": "detection | depth | walkable | ocr | asr | vad | tts | object_embed | face_embed | place_embed",
      "role": "PRIMARY | FALLBACK_1 | FALLBACK_2",
      "runtime": "LITERT | ONNX_RUNTIME | SHERPA_ONNX",
      "execution_provider": "CPU | GPU | NPU",
      "artifact_path": "relative/path/inside/assets_or_verified_store",
      "version": "semver or pinned upstream tag",
      "sha256": "64-char lowercase hex SHA-256 digest",
      "size_bytes": 0,
      "promotion_stage": "CANDIDATE | BENCHMARKED | DEVICE_VALIDATED | APPROVED_FOR_PRODUCT_USE | RELEASE_CLEARED",
      "license_spdx_or_ref": "SPDX ID or P3-OD-11 legal ref",
      "input_spec": {
        "tensor_format": "string",
        "coordinate_frame": "SENSOR_IMAGE_2D | CAMERA_OPTICAL_3D | AUDIO_PCM_16KHZ | N_A"
      },
      "memory_budget_mb": {
        "pss_max_mb": 0,
        "native_max_mb": 0
      },
      "rollback_target_model_id": "nullable string"
    }
  ]
}
```

## 2. Verification & Integrity Rules (`P3-OD-13`)

1. **Pre-load SHA-256 check**: `:adapters:ai-runtime` MUST compute the SHA-256 digest of the model artifact and reject loading if it does not match the pinned manifest `sha256`.
2. **No silent fallback to unverified artifacts**: Any checksum mismatch or missing manifest entry MUST emit a typed `DomainError.PolicyViolation` / integrity failure and route to an approved verified fallback or safe degraded state (`Indeterminate`).
3. **Manifest pinning & signing**: Production manifests MUST be cryptographically signed/pinned inside the signed APK bundle and tracked in the project SBOM before Release Clearance (`P3-OD-13`).
4. **Rollback safety**: Rollback targets MUST themselves be verified against a pinned manifest entry and compatible `:core:contracts` schema version.
