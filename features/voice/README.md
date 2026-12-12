# `:features:voice`

Pure Kotlin JVM offline multilingual voice interaction, intent parsing, multi-turn dialogue state machine, and TTS fault-isolated delivery (`FR-038..044`, `FR-065`, `SC-11`, `AT-07`, `P2-INT-003`, `P2-INT-005`, `P2-INT-011`).

## Purpose & Ownership
Owns offline ASR-to-intent/slot parsing (`RuleBasedMultilingualIntentParser`), TTL-governed multi-turn dialogue state tracking (`MultiTurnDialogueStateMachine`), and voice pipeline orchestration (`VoiceInteractionPipeline`) connecting explicit user audio capture -> VAD -> ASR -> SpeechPolicy -> TTS.

## Structure
- `src/main/kotlin/com/wameed/vision/features/voice/RuleBasedMultilingualIntentParser.kt`
- `src/main/kotlin/com/wameed/vision/features/voice/MultiTurnDialogueStateMachine.kt`
- `src/main/kotlin/com/wameed/vision/features/voice/VoiceInteractionPipeline.kt`

## Public API
- `RuleBasedMultilingualIntentParser`, `MultilingualIntentParser`
- `MultiTurnDialogueStateMachine`, `DialogueResolutionResult`
- `VoiceInteractionPipeline`, `VoicePipelineEngines`, `VoicePipelineCollaborators`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, Kotlin stdlib, `kotlinx-coroutines-core`, JUnit 5 & `:core:common` test fixtures (test only).
- **Forbidden**: `:features:perception`, `:features:spatial-safety` (or any sibling `:features:*`), `:adapters:*`, `android.*`, `androidx.*`, `sherpa-onnx` concrete JNI APIs, `AudioRecord`, `TextToSpeech`.

## Data Flow
Receives explicit Push-to-Talk or user-triggered audio chunks through `AudioCaptureGateway`, detects speech via `VadEnginePort`, transcribes via `AsrEnginePort`, separates ASR accuracy (`ASR_TRANSCRIPT`) from intent/slot parsing (`INTENT_CLASSIFICATION`), resolves multi-turn pronouns/corrections/topic-switches within TTL, enforces priority preemption via `SpeechPolicyPort`, and plays audio via `TtsEnginePort` with explicit availability reporting.

## Lifecycle/Resources
Forbids always-on background microphone capture, enforces capture session teardown on completion or `PERMISSION_DENIED` revocation (`P2-INT-005`), and expires stale dialogue context strictly by monotonic TTL (`FR-041`).

## Error Handling
Captures microphone permission revocation cleanly as `PERMISSION_ERROR`, rejects gibberish/noise without false command activation (`UNKNOWN_INTENT`), and isolates `TtsEnginePort` failures (`P2-INT-011`) so upstream `SafetySupervisor` decisions are never cancelled or blocked.

## Testing
Unit and pipeline integration tests in `VoiceInteractionPipelineTest` verify Egyptian Arabic / MSA / English / code-switching intents, multi-turn pronoun resolution and user corrections, expired context rejection, noise false-activation suppression (`AT-07`), user barge-in (`FR-042`), mid-dialogue mic permission revocation (`P2-INT-005`), and TTS failure isolation (`P2-INT-011`).

## Extension/Replacement
`VadEnginePort`, `AsrEnginePort`, and `TtsEnginePort` decouple offline speech model backends (`sherpa-onnx` Whisper/Silero candidates, Android/Egyptian TTS candidates) behind swappable ports (`ADR-005`, `P3-OD-04`, `P3-OD-05`).

## Constraints
- Pure Kotlin JVM only; zero `android.*`/`androidx.*` imports.
- Zero direct imports from sibling `:features:*` or `:adapters:*` modules.
- No bundled model weights; `P3-OD-04` and `P3-OD-05` remain open.
