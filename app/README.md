# `:app`

Android Application composition root shell for `com.wameed.vision`.

## Purpose & Ownership
Owns Android application startup (`WameedApplication`), the minimal TalkBack-accessible `MainActivity` placeholder, Android manifest configuration, and future composition root wiring. Contains zero business, perception, or safety logic.

## Structure
- `src/main/AndroidManifest.xml`: Application and launcher activity declarations (strictly offline).
- `src/main/kotlin/com/wameed/vision/WameedApplication.kt`: Application shell entry point.
- `src/main/kotlin/com/wameed/vision/MainActivity.kt`: TalkBack-accessible placeholder activity.
- `src/main/res/`: Accessible placeholder layout, strings, theme, and launcher icon.

## Public API
- `com.wameed.vision.WameedApplication`
- `com.wameed.vision.MainActivity`

## Allowed & Forbidden Dependencies
- **Allowed**: `:core:common`, `:core:contracts`, `:core:domain`, `:core:coordination`, `:core:application`, `:features:perception`, `:features:spatial-safety`, `:features:voice`, `:features:memory`, `:features:navigation`, `:features:agent`, `:presentation`, `:adapters:android`, `:adapters:ai-runtime`, `:adapters:persistence`, `androidx.core:core-ktx`, `androidx.activity:activity`.
- **Forbidden**: `android.permission.INTERNET`, network clients, direct feature business logic, or bundled `.tflite`/`.onnx`/`.bin` binaries.

## Data Flow
In WP-01, `:app` renders a static TalkBack-accessible status screen and performs no runtime data routing or domain execution.

## Lifecycle/Resources
Managed by Android `Application` and `ComponentActivity` lifecycles. No background services, camera handles, audio streams, or buffer leases are allocated in WP-01.

## Error Handling
Placeholder UI has no runtime failure paths in WP-01; future composition wiring will map core `AppResult` / `DomainError` outcomes to accessible user feedback.

## Testing
Verified by Android Lint (`lintDebug` / `lintRelease`), Detekt, and repository guardrail tests (confirming absence of `android.permission.INTERNET`).

## Extension/Replacement
Future work packages will inject runtime adapters into `:core:application` and `:core:coordination` from `WameedApplication` while keeping `MainActivity` thin and accessible.

## Constraints
- `applicationId = "com.wameed.vision"`
- `compileSdk = 35`, `targetSdk = 35`, `minSdk = 24`
- Must remain TalkBack-accessible and strictly offline.
