# Rafiq UI Restoration and Speech Recovery

Updated: 2026-12-12 (Africa/Cairo)

## Reference UI inspection

The private `ANAS-2004-Cu/rafiq-vision-assistant` repository was inspected through its source tree and Kotlin/XML sources. Its `MainActivity` is a portrait, single-surface experience rather than a conventional multi-screen app:

- Visual mode shows the camera preview and a custom Canvas detection/HUD overlay. Detection boxes use red for danger, yellow for caution, and green for safe; the compact HUD reports FPS, memory, model, motion, timing, TTS voice, last command, and last alert.
- A floating bilingual `Visual Demo` / `Blind Black Screen` toggle switches modes. It is large, high contrast, and reachable by touch.
- Blind mode hides the camera and detections behind a full black touch surface. Long press interrupts speech and starts listening; double tap requests OCR; swipe down interrupts speech. Accessibility click and long-click actions provide OCR and voice equivalents. Haptics acknowledge actions.
- Setup progress is announced/logged, not presented as a separate onboarding screen. The visual elements are drawn in code; the repo has no custom illustration/icon asset set to port.

The inspected reference files were `app/src/main/java/com/rafiq/app/MainActivity.kt`, `DetectionOverlayView.kt`, `BlindTouchSurface.kt`, `TouchGestureHandler.kt`, `SetupUiState.kt`, `app/src/main/res/values/strings.xml`, `themes.xml`, and `AndroidManifest.xml`.

## Current WAMEED UI comparison

WAMEED currently uses an XML layout with a persistent header, safety badge, permission banner, and three tab surfaces: live camera, OLED saver, and system console. The live surface includes its camera and bounding-box overlay plus OCR and person-registration actions. A separate bottom control area exposes start, push-to-talk, stop, and the three tabs. The app has real capabilities that are not in Rafiq's reference UI, so restoration needs to preserve those actions while moving to the reference's camera-first visual mode and black tactile mode. The system console remains reachable as a secondary diagnostic surface. Existing WAMEED safety state, overlay data, consented person registration, OCR, awareness lifecycle, and permission handling remain the sources of truth.

## Repetition and interruption diagnosis

Observed path: camera frame publication -> live perception pipeline -> detection -> temporal tracking -> spatial reasoning -> safety supervisor -> speech policy dispatcher -> runtime bridge -> serialized playback coordinator -> Android TTS.

1. Detection observations use IDs derived from frame sequence and detection index. The temporal tracker can match an observation to a persistent `trk-N` ID, but `DefaultSpatialReasoningService.buildHazardCandidate` currently assigns `cand-${obs.observationId}` instead of using the matched track. Thus the same physical object has a fresh candidate identity every frame.
2. `DefaultSafetySupervisor.evaluate` dispatches a speech directive for every hazard assessment. Its guidance key is based on category and direction, and the dispatcher only deduplicates for 2 seconds. It does not encode persistent object identity or a meaningful change in proximity/severity.
3. A critical directive can force-interrupt a current critical directive. Direction jitter or another candidate becoming top-ranked can therefore flush active TTS even when the same hazard remains.
4. `LivePipelineRuntimeBridge.maybeSpeakSafetyDirective` runs after processed frames and can call `speakIfEligible` repeatedly for the same active message ID. Android TTS is submitted again with that ID; its pending callback map is keyed by ID, so a duplicate can overwrite completion tracking. The bridge's 2.5-second cooldown is only a secondary time gate and does not represent hazard lifecycle.
5. Directives have a 500 ms default validity window while spoken sentences can run longer. Re-evaluating expiry while the utterance is active risks cancelling policy state before actual playback completion.
6. Registered face announcements have a 5-second cooldown and can repeat while a face remains continuously visible; there is no disappearance/reappearance state.
7. Localized alert text chooses the first spatial candidate and first non-face box, which can mismatch the candidate that actually determined the prioritized safety directive.

The main reliability fix should carry matched track identity to the hazard candidate, remember the currently announced event state, and speak only for a new hazard or a meaningful escalation (closer proximity, higher severity, or materially changed direction). It should allow a newly critical event to preempt ambient speech, while suppressing repeated submissions of the same in-flight safety message. Only fresh, complete evidence confirming no hazards resets the event lifecycle; partial or invalid frames do not. Candidate selection and localized wording should refer to the same prioritized candidate. Safety decisions remain owned by the safety supervisor, independently of agent actions.

## TTS length and completion diagnosis

`AndroidSystemTtsAdapter` submits the complete payload in one `TextToSpeech.speak` call. There is no check against Android's maximum input length and no bounded chunk strategy for long OCR text. The callback-based completion path is present, but repeated submission of one message ID can replace its pending callback. Critical/high priorities use `QUEUE_FLUSH`, so an unnecessary resubmission can interrupt an active sentence. The TTS work should preserve asynchronous completion and user interruption semantics, bound long text into safe chunks, and avoid arbitrary semantic truncation.

## Recovery verification

This file records source inspection before implementation. After changes, update `RECOVERY_STATUS.md` with focused tests, repository gates, APK details, and device availability. The user's requested ADB install/launch/logcat check depends on a connected Android device; the previous recorded inventory had none and must be checked again after source work.
