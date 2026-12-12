# `:core:contracts`

Pure Kotlin JVM boundary contracts, event schemas, validity normalizers, and buffer lease ports.

## Purpose & Ownership
Owns canonical cross-boundary metadata, schema validation, and port contracts (`EventEnvelope`, `EventSchemaRegistry`, `EventValidator`, `Freshness`, `EvidenceCompleteness`, `EvidenceValidity`, `EvidenceValidityNormalizer`, `ExecutionStatus`, `CoordinateFrame`, `DomainConfidence`, `PayloadReference`, `BufferLeaseState`, `BufferLeaseManager`, `IdempotencyStore`, `DeadLetterOrIsolatedResultSink`).

## Structure
- `src/main/kotlin/com/wameed/vision/core/contracts/EventEnvelope.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/EventSchemaRegistry.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/Freshness.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/EvidenceCompleteness.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/ExecutionStatus.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/CoordinateFrame.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/BufferLeaseState.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/BufferLeaseContracts.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/Ports.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/platform/CameraPlatformContracts.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/platform/AudioCaptureContracts.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/platform/SensorAndEpochContracts.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/runtime/RuntimeModels.kt`
- `src/main/kotlin/com/wameed/vision/core/contracts/runtime/RuntimePorts.kt`

## Public API
- `EventEnvelope<T : ContractPayload>`, `PayloadReference`, `DomainConfidence`, `ConfidenceEvidenceType`
- `EventSchemaDefinition`, `EventSchemaRegistry`, `EventValidator`
- `Freshness`, `EvidenceCompleteness`, `EvidenceValidity`, `EvidenceValidityNormalizer`
- `ExecutionStatus`, `CoordinateFrame` (`IMAGE_FRAME`, `CAMERA_OPTICAL_FRAME`, `DEVICE_FRAME`, `LOCAL_WORLD_FRAME`, `UNKNOWN`)
- `BufferLeaseState` (`ALLOCATED`, `PUBLISHED`, `LEASED`, `EXPIRED`, `RELEASED`), `BufferPoolKind`, `BufferDropReason`, `BufferDescriptor`, `LeaseToken`, `NativeWorkToken`, `BufferPoolMetrics`, `BufferRecord`, `BufferLeaseManager`
- `ContractPayload`, `Port`, `InboundPort`, `OutboundPort`, `IdempotencyStore`, `IsolatedResultRecord`, `DeadLetterOrIsolatedResultSink`
- Platform Ports: `CameraSessionGateway`, `CameraSessionState`, `CameraCapabilityReport`, `CameraFrameMetadata`, `PixelFormatType`, `AudioCaptureGateway`, `AudioCaptureState`, `SensorGateway`, `SensorCapabilityReport`, `MotionSample`, `SensorSampleReliability`, `Vector3`, `Quaternion`, `SessionEpochGuard`
- Runtime & Resource Ports: `RuntimeEngineType`, `AcceleratorType`, `ServiceCapabilityType`, `ModelPromotionStatus`, `CandidateTrackRole`, `ModelManifest`, `WorkloadProfile`, `MemorySnapshot`, `ThermalSeverity`, `DeviceCapabilityProfile`, `ThreadBudgetPlan`, `ResourceAdaptationRecommendation`, `ModelIntegrityVerifier`, `VerifiedModelArtifact`, `ModelSessionHandle`, `RuntimeInferenceInput`, `RuntimeInferenceOutput`, `ServiceRuntimeAdapter`, `ModelResidencyManager`, `DeviceResourceProfiler`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, Kotlin stdlib, JUnit 5 (test only).
- **Forbidden**: `:core:domain`, `:core:coordination`, `:core:application`, `:app`, `android.*`, `androidx.*`, `org.onnxruntime.*`, `com.google.ai.edge.litert.*`, `androidx.room.*`.

## Data Flow
Defines typed envelopes, schema rules, and buffer/idempotency port contracts passed between producers and consumers via `:core:coordination`.

## Lifecycle/Resources
Pure immutable contracts, state enums, and stateless/registry validation rules; manages no live runtime buffers itself.

## Error Handling
`EventValidator` rejects unregistered `eventType`, unsupported `schemaVersion`, or disallowed `event.status` with `AppResult.Failure(DomainError(..., ErrorCategory.DATA_ERROR))` without crashing or misclassifying unknown statuses as success (`P2-INT-019`).

## Testing
Verified via JUnit 5 unit and contract tests (`EventEnvelopeTest`, `EvidenceValidityNormalizerTest` for `P2-INT-018`, `EventSchemaValidatorTest` for `P2-INT-019`), Detekt, and architectural dependency guardrail tests.

## Extension/Replacement
New event types register an `EventSchemaDefinition` in `EventSchemaRegistry`; new payloads extend `ContractPayload`; runtime/storage adapters implement `InboundPort` or `OutboundPort`.

## Constraints
- Depends ONLY on `:core:common`.
- Must preserve orthogonal `Freshness` vs `EvidenceCompleteness` (`P2-INT-018`) and explicit `CoordinateFrame` semantics.
- Strictly separates `EventEnvelope.status` from `OperationOutcome.executionStatus` (`P2-INT-019`).
