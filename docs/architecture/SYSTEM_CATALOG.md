# WAMEED Vision — Complete 16-Module System Catalog (`ADR-016`)

This catalog documents every finalized Gradle module, its package ownership, core abstractions, and safety/privacy invariants across **WAMEED Vision** (`com.wameed.vision`).

## 1. Overview of the 16 Modules

| Layer | Gradle Module | Plugin Convention | Primary Responsibility |
|---|---|---|---|
| **Shell** | `:app` | `wameed.android.application` | Composition root (`WameedApplication`), `LivePipelineRuntimeBridge`, 3-screen OLED dark `MainActivity` + `BoundingBoxOverlayView`, build-time `provisionOfflineModels` (`SHA-256`), merged manifest `INTERNET` removal (`tools:node="remove"`). |
| **UI** | `:presentation` | `wameed.android.library` | Interaction modes & 3-screen tabs (`LIVE_VISION`, `OLED_BLACK_SAVER`, `SYSTEM_CONSOLE`), `DetectedBoxUiModel`, `SystemConsoleTelemetry`, voice tab switching, RTL/LTR state, `ExecutionSystemActivityConsole`. |
| **Core** | `:core:common` | `wameed.kotlin.jvm` | Dual `Clock`, typed IDs, `AppResult`, `DomainError`, `SafetyDecisionState`, `DepthEstimateType`, `PriorityClass`. |
| **Core** | `:core:contracts` | `wameed.kotlin.jvm` | `EventEnvelope`, `EventSchemaRegistry`, `EvidenceValidityNormalizer`, all domain & adapter ports. |
| **Core** | `:core:domain` | `wameed.kotlin.jvm` | Immutable `SafetyDecisionRecord` enforcing non-clear-path & no `isSafe: Boolean` invariants. |
| **Core** | `:core:coordination` | `wameed.kotlin.jvm` | `DefaultEventRouter`, `DefaultContextStore`, `DefaultTaskCoordinator`, `DefaultResourceScheduler`, `DefaultBufferLeaseManager`, `PrioritySpeechPolicyDispatcher`. |
| **Core** | `:core:application` | `wameed.kotlin.jvm` | Pure-common orchestrators (`LiveAwarenessVerticalSliceCoordinator`, `VoiceInteractionOrchestrator`, `MemoryOrchestrator`, `NavigationOrchestrator`, `AgentCoordinator`) & guardrails. |
| **Feature** | `:features:perception` | `wameed.kotlin.jvm` | `DefaultObjectDetectionService`, `TemporalObjectTracker`, `DefaultOnDemandOcrService`, `LivePerceptionPipeline`. |
| **Feature** | `:features:spatial-safety` | `wameed.kotlin.jvm` | `DefaultSpatialReasoningService`, `DefaultSafetySupervisor` (`ADR-004` sole safety authority). |
| **Feature** | `:features:voice` | `wameed.kotlin.jvm` | `RuleBasedMultilingualIntentParser`, `MultiTurnDialogueStateMachine`, `VoiceInteractionPipeline` (Arabic/English/code-switch + barge-in). |
| **Feature** | `:features:memory` | `wameed.kotlin.jvm` | `DefaultObjectMemoryService` (`HybridObjectQueryPlanner`), `ConsentGatedPeopleMemoryService`, `DefaultPlaceMemoryService`. |
| **Feature** | `:features:navigation` | `wameed.kotlin.jvm` | `KnownPlaceGraphRouter`, `IndoorLocalizationEstimator`, `SafetyGatedNavigationService`. |
| **Feature** | `:features:agent` | `wameed.kotlin.jvm` | All 9 canonical Agent components (`IntentResolver` .. `ResponseComposer`) + `HybridAgentOrchestrator`. |
| **Adapter** | `:adapters:android` | `wameed.android.library` | `AndroidClock`, `AndroidSessionEpochGuard`, `CameraXSessionAdapter` (with dynamic preview attach/detach & YUV extraction), `AndroidAudioCaptureAdapter`, `AndroidSensorGateway`, `AndroidSystemTtsAdapter`, `AndroidOfflineSpeechRecognizerAdapter`. |
| **Adapter** | `:adapters:ai-runtime` | `wameed.android.library` | `Sha256ModelIntegrityVerifier`, `DefaultModelResidencyManager`, `ResilientServiceRuntimeOrchestrator`, `AndroidDeviceResourceProfiler`, `LiteRtObjectDetectorAdapter`, `MlKitOfflineOcrAdapter`, `CpuReferenceRuntimeAdapter`. |
| **Adapter** | `:adapters:persistence` | `wameed.android.library` | `AndroidKeystoreEnvelopeCipher`, `EncryptedConsentRegistry`, `AtomicEncryptedFileVault`, `BoundedLocalVectorIndexAdapter`, `TransactionalLocalPersistenceAdapter`. |

## 2. Core Safety, Privacy & Architectural Invariants
1. **No `isSafe: Boolean` Anywhere**: `SafetyDecisionState` distinguishes `HAZARD_DETECTED`, `POTENTIAL_HAZARD`, `INSUFFICIENT_EVIDENCE`, `CONFLICTING_EVIDENCE`, and `NO_HAZARD_OBSERVED_IN_VALID_REGION` (`ADR-004`, `FR-056`).
2. **Zero Cross-Feature or Feature-to-Adapter Coupling**: Enforced automatically by `ArchitectureGuardrailTest` (`P2-INT-023`).
3. **Priority & Memory Protection**: `BufferLeaseManager` reference-counts leases (`ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED`), `ModelResidencyManager` never evicts active `SAFETY_CRITICAL` models (`P2-INT-008`), and `PrioritySpeechPolicyDispatcher` lets `CRITICAL_SAFETY_ALERT` preempt dialogue immediately (`P2-INT-003`).
4. **Local-First & Offline Privacy**: Zero `android.permission.INTERNET`, fail-closed Keystore envelope cipher (`P3-OD-07`), consent-gated closed-set People Memory (`P2-INT-020`), and verified 6-store deletion with `DELETION_INCOMPLETE` quarantine (`P2-INT-021`).
5. **Untrusted Text & Non-Bypassable Safety**: OCR text, speech transcripts, and optional language planners never own safety, distance, clear-path, or consent decisions (`Phase 2`, Sec. 10.4).
