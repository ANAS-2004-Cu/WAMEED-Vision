# Model Lifecycle, Training, Quantization & Swap Guide

This guide explains how to train, fine-tune, quantize, export, SHA-256 pin, swap, validate, and roll back AI models in **WAMEED Vision** without ever coupling ML runtime code to `:features:*`, `:core:domain`, or `:presentation`.

---

## 1. Offline Training, Fine-Tuning, Distillation & Quantization

1. **Isolate the Training Environment**:
   - All training, distillation, and post-training quantization (PTQ / QAT) runs strictly offline or in dedicated research workstations — **never** on the target Android handset (`Samsung Galaxy A23` / `Snapdragon 680`).
   - Never commit `.tflite`, `.onnx`, `.bin`, or `.gguf` weights into Git or ship training scripts inside `:app` / `:adapters:*`.

2. **Dataset Provenance & License Verification (`P3-OD-11`)**:
   - Record dataset license, split provenance, and bias/lighting coverage (indoor hallways, low light, stairs/drop-offs, Egyptian Arabic & code-switched speech) before promoting any checkpoint past `CANDIDATE`.
   - Reject datasets or pretrained checkpoints whose license forbids commercial or assistive deployment (for example, `MobileCLIP2-S0` and `XTTS-v2` CPML are explicitly barred from commercial release).

3. **Compare Quantization Formats (`FP32` / `FP16` / `INT8`)**:
   - Evaluate quantization degradation on calibrated holdout sets before packaging:
     - **FP32**: Reference parity oracle (`Accuracy` baseline, highest RAM & CPU latency).
     - **FP16**: Intermediate GPU/CPU check; watch Snapdragon 680 CPU throughput.
     - **INT8 (Per-Channel Static/Dynamic)**: Preferred CPU target when F1 / mAP / WER degradation remains within service acceptance tolerances; verify tail latency and memory footprint.

4. **Export to Approved Runtime Formats (`ADR-005`, `ADR-006`)**:
   - **LiteRT (`CompiledModel` / `.tflite`)**: Vision detection, semantic segmentation, monocular depth, lightweight image embeddings.
   - **ONNX Runtime (`.onnx` ORT format)**: Depth / embedding alternatives requiring ops absent in LiteRT.
   - **sherpa-onnx (`.onnx` + `.txt` tokens)**: Multilingual ASR, Silero VAD, and offline acoustic TTS pipelines.

---

## 2. Artifact Pinning & `ModelManifest` Verification

Every candidate artifact must be described by a signed/verified `ModelManifest` (`com.wameed.vision.core.contracts.runtime.ModelManifest`) before `Sha256ModelIntegrityVerifier` will permit loading:

1. **Compute SHA-256 Checksum**:
   - Windows PowerShell: `Get-FileHash -Algorithm SHA256 .\my_model.tflite`
   - Linux / macOS: `sha256sum my_model.tflite`
   - Store the lowercase hex digest in `ModelManifest.sha256Checksum`. Any runtime byte mismatch fails closed (`ErrorCategory.DATA_ERROR`) and triggers fallback / rollback (`P2-INT-013`, `P3-OD-13`).

2. **Populate Mandatory Manifest Fields**:
   - `modelId` & `version` (immutable semantic or date-pinned version).
   - `serviceType`: `ServiceCapabilityType` (`OBJECT_DETECTION`, `SEMANTIC_SEGMENTATION`, `DEPTH_ESTIMATION`, `IMAGE_EMBEDDING`, `OCR`, `ASR`, `VAD`, `TTS`, `FACE_EMBEDDING`, `PLACE_DESCRIPTOR`).
   - `inputWidth`, `inputHeight`, `colorOrder` (`RGB` vs `BGR`), `normalizationSpec` (`0_TO_1`, `MEAN_STD`, etc.).
   - `coordinateFrame`: Explicitly declare `CoordinateFrame.IMAGE_FRAME` or `CAMERA_OPTICAL_FRAME` — never mix camera and device frames implicitly.
   - `supportedAbis`: e.g., `listOf("arm64-v8a")` (plus `armeabi-v7a` only if verified).
   - `preferredEngine` & `supportedAccelerators`: Default `AcceleratorType.CPU`; `NPU_DELEGATE` remains `false` on Snapdragon 680 (`P3-OD-01`).
   - `estimatedPeakRamMb`: Measured peak footprint contributing to the `800 MB` operating target (`1000 MB` margin / `1024 MB` hard ceiling).
   - `commercialCleared` & `licenseId`: Explicit gate linked to `P3-OD-11`.

3. **Promotion Lifecycle (`ModelPromotionStatus`)**:
   - `CANDIDATE` -> `BENCHMARKED` -> `DEVICE_VALIDATED` -> `APPROVED_FOR_PRODUCT_USE` -> `RELEASE_CLEARED`.
   - Candidate manifests under `docs/model-registry/candidates/` remain strictly `CANDIDATE` until physical Galaxy A23 validation clears all open gates.

---

## 3. Swapping Models Safely in Code (`:adapters:ai-runtime` & `:app`)

WAMEED Vision isolates model runtimes behind `ServiceRuntimeAdapter` (`:core:contracts`) and `ResilientServiceRuntimeOrchestrator` (`:adapters:ai-runtime`). **No changes are required in `:features:*` or `:core:domain`** when swapping models.

1. **Implement or Configure a `ServiceRuntimeAdapter`**:
   - Create/update your runtime adapter in `:adapters:ai-runtime` implementing `ServiceRuntimeAdapter`.
   - Keep native pointers (`OrtSession`, LiteRT `CompiledModel`, `sherpa-onnx` handles) strictly private inside the adapter; return only typed `RuntimeInferenceOutput` and opaque `ModelSessionHandle`.
2. **Respect Buffer Lease & Cancellation Fences (`ADR-011`, `P2-INT-024`)**:
   - Acquire `ModelSessionHandle` lazily on demand via `ModelResidencyManager` (never auto-load all models on cold start).
   - Never retain raw `ImageProxy` or `ByteBuffer` references after native work completes or task timeout fires.
3. **Register Ordered Chain in `WameedApplication`**:
   - Register `Primary -> Fallback 1 -> Fallback 2 -> CPU_REFERENCE` chains inside `WameedApplication.wireRuntimeAndSafetyPipeline()`.
   - When `Primary` fails checksum validation or throws at inference time (`P2-INT-007`), `ResilientServiceRuntimeOrchestrator` isolates the provider, transitions cleanly to `Fallback 1`, and marks `isDegradedFallback = true` when fidelity is reduced.

---

## 4. Domain-Specific Model Playbook

| Service Family | Research Candidates (`CANDIDATE` Only) | Critical Domain & Contract Constraints |
|---|---|---|
| **Vision Detection & Segmentation** | `YOLO26n` (benchmarked vs `YOLOv8n` / `YOLOv10n` / `SSD-MobileNet`), `YOLO26n-sem` / `Fast-SCNN` | Output in `CoordinateFrame.IMAGE_FRAME`. Never allow object absence to claim `path is clear`. Safety-critical residency cannot be evicted (`P2-INT-008`, `P3-OD-11`). |
| **Monocular Depth Estimation** | `Depth Anything V2 Small`, `FastDepth` | Uncalibrated models MUST emit `DepthEstimateType.RELATIVE_DEPTH` without metric `meters` claims (`AT-02`). Keep cadenced/optional (`FR-063`, `FR-064`, `P3-OD-02`). |
| **On-Demand OCR** | Multilingual Arabic + English OCR engines | Recognized text MUST be tagged `ToolInputTrustSource.UNTRUSTED_OCR_TEXT` and quarantined by `AgentContextBuilder` (`Phase 2`, Sec. 10.4). Never execute OCR as agent commands. |
| **Speech Recognition & VAD** | `Whisper Tiny / Base Multilingual` (`sherpa-onnx`), `Silero VAD` | Explicit Push-to-Talk + VAD activation only (no always-on background mic). Separate command accuracy vs open-ended Egyptian / code-switch WER (`P3-OD-04`). `QwenCleo-ASR 1.7B` is reference only. |
| **Offline Egyptian TTS** | `VoiceTut-TTS 0.6B` (reference only) | **No offline Egyptian TTS model is approved yet (`P3-OD-05`).** Report `DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE` unless a verified offline Egyptian voice is installed on device; `XTTS-v2` blocked by CPML. |
| **Object, Face & Place Embeddings** | `MobileNetV3 / MediaPipe` hybrid visual channel + color/OCR/attributes | Face embeddings live isolated inside `MemoryDomainType.PEOPLE_MEMORY` (`ConsentScope.PEOPLE_RECOGNITION`). Object retrieval must pair embedding similarity with multi-view corroboration & hard-negative rejection (`P2-INT-022`, `P3-OD-03`). Vector dimensions must match `BoundedLocalVectorIndexAdapter` index metadata. |

---

## 5. Replacement Gate Verification & Rollback

Before promoting a swapped model beyond `CANDIDATE`:
1. **Host Parity & Boundary Suite**: Run `.\gradlew.bat clean build check --offline "-Pkotlin.compiler.execution.strategy=in-process"` — verify zero Detekt/Lint/guardrail failures and all 90+ host unit & Robolectric tests pass.
2. **Physical Galaxy A23 Memory Audit (`ADR-012`)**:
   - Run `adb shell dumpsys meminfo com.wameed.vision` across sustained Active Awareness + voice + memory workloads.
   - Verify `TOTAL PSS` stays within the `800 MB` operating target, never exceeds `1000 MB` sustained (`800 MB + 200 MB` margin), and strictly never crosses `1024 MB` (`1 GB` hard stop) without summing overlapping `RSS` or `JavaHeap` on top of `PSS`.
3. **Instant Rollback**:
   - Retain the last-known-good `ModelManifest` JSON and SHA-256 digest cleanly versioned.
   - On regression (`P3-OD-13`), revert the active manifest pointer (`Sha256ModelIntegrityVerifier` fallback pin) so cold startup verifies the prior SHA-256 without corrupting encrypted local stores.
