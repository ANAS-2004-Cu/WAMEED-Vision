# `:presentation`

Android accessibility, interaction surface state, and operational diagnostics UI module (`Phase 2`, Sec. 12).

## Purpose & Ownership
Owns accessible presentation state holders, `AUDIO_FIRST`, `VISUAL_AUDIO`, `TOUCH_ASSISTED`, and `DEMO_DIAGNOSTIC` interaction surface models, RTL/LTR locale switching, TalkBack alert projections, and the `ExecutionSystemActivityConsole`. Contains zero inference, hardware, or domain policy logic.

## Structure
- `src/main/AndroidManifest.xml`: Strictly offline library manifest (zero `INTERNET` permission).
- `src/main/kotlin/com/wameed/vision/presentation/PresentationState.kt`: Interaction modes, banner state, activity console, and accessibility state holder.
- `src/test/kotlin/com/wameed/vision/presentation/PresentationAccessibilityTest.kt`: Robolectric & state verification tests.

## Public API
- `InteractionSurfaceMode`, `AccessibleAlertBannerState`, `ExecutionActivityConsoleEntry`
- `ExecutionSystemActivityConsole`, `AccessibilityUiState`, `WameedAccessibilityStateHolder`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:domain`, `:core:application`, AndroidX UI/Core/Lifecycle, Coroutines, JUnit 4 / Robolectric (test only).
- **Forbidden**: `:core:contracts` (raw event/adapter ports), `:features:*`, `:adapters:*`, `android.permission.INTERNET`, inference/DB APIs, hidden Chain-of-Thought rendering.

## Data Flow
Observes `SafetyDecisionRecord` and operational execution summaries from `:core:domain` / `:core:application`, projects non-color-only TalkBack-accessible banners and RTL/LTR UI state, and logs sanitized operational events to `ExecutionSystemActivityConsole`.

## Lifecycle/Resources
In-memory `StateFlow` state holders managed cleanly without static `Context` leaks or background threads.

## Error Handling
Projects explicit uncertainty caveats (`INSUFFICIENT_EVIDENCE`, `CONFLICTING_EVIDENCE`, stale freshness notes) and triggers immediate Active Awareness stop controls without crashing.

## Testing
Verified via `PresentationAccessibilityTest`, `:app` UI/E2E tests, Android Lint, and Detekt.

## Extension/Replacement
Jetpack Compose or XML screens bind directly to `WameedAccessibilityStateHolder.uiState` while preserving all accessibility and privacy contracts.

## Constraints
- Never exposes hidden Chain-of-Thought reasoning (`Phase 2`, Sec. 12).
- Never logs raw camera frames, raw audio, faces, or full OCR text by default.
- Never depends on `:core:contracts`, `:features:*`, or `:adapters:*`.
