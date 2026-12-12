# `:features:navigation`

Pure Kotlin JVM known-environment indoor navigation, localization, and safety-gated guidance feature module.

## Purpose & Ownership
Implements indoor localization over known saved `Place` maps (`FR-012..018`), dynamic corridor/region rerouting on environment changes (`FR-017`), explicit loss-of-localization detection (`AT-06`), and strict separation between navigation route proposals and `SafetySupervisorService` safety authority (`ADR-004`, `WP-08`).

## Structure
- `src/main/kotlin/com/wameed/vision/features/navigation/KnownPlaceGraphRouter.kt`
- `src/main/kotlin/com/wameed/vision/features/navigation/IndoorLocalizationEstimator.kt`
- `src/main/kotlin/com/wameed/vision/features/navigation/SafetyGatedNavigationService.kt`
- `src/test/kotlin/com/wameed/vision/features/navigation/NavigationFeaturesTest.kt`

## Public API
- `KnownPlaceGraphRouter`, `RoutePlanResult`
- `IndoorLocalizationEstimator`
- `SafetyGatedNavigationService`, `NavigationServiceCollaborators`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `kotlinx-coroutines-core`, JUnit 5 (test only).
- **Forbidden**: `:features:*` (including `:features:memory`, `:features:spatial-safety`, `:features:perception`, `:features:voice`), `:adapters:*`, `android.*`, `androidx.*`.

## Data Flow
Receives `Place` / `PlaceMatchOutcome`, landmark observations, IMU `MotionSample`, `CoordinateTransformApproval`, and live `SafetyAlertDirective` / `SpatialFrameAssessment`; emits `UserLocalizationEstimate` and safety-gated `NavigationGuidanceDecision` plus `navigation.*` events via `EventRouter`.

## Lifecycle/Resources
In-memory session-scoped localization tracking tied to `SessionId` and `ContextStore`. Call `invalidateStaleLocalization` or stop the session to clear stale guidance immediately (`FR-057`).

## Error Handling
Returns typed `AppResult` / explicit `LocalizationStatus` (`AMBIGUOUS_CORRIDOR`, `FLOOR_TRANSITION_UNCERTAIN`, `LOCALIZATION_LOST`, `UNMAPPED_ENVIRONMENT`) and safety overrides (`HOLD_POSITION_SAFETY_OVERRIDE`, `RELOCALIZATION_REQUIRED`) without claiming confident directional turns when uncertain.

## Testing
Verified via `NavigationFeaturesTest` (`FR-012..018`, `AT-06`, safety override, uncalibrated frame guard) and `:app` integration tests.

## Extension/Replacement
Implements `IndoorNavigationPort` defined in `:core:contracts`; future map-alignment or visual-inertial fusion upgrades swap behind `IndoorNavigationPort`.

## Constraints
- Known/controlled environments only; no universal GPS-denied indoor positioning claims.
- Device heading (`DEVICE_FRAME`) is explicitly flagged `headingIsDeviceOnlyNotWalkingDirection = true` (`P3-OD-14`).
- Navigation cannot override `SafetySupervisorService` decisions (`ADR-004`).
