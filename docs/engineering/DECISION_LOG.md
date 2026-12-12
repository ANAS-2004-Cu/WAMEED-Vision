# Engineering Decision Log

## 2026-12-12 — Fail closed when detector input is unavailable

The live detector returns degraded output when no staged YUV frame matches the inference request. Returning a successful complete result with an empty detection map could be interpreted as a clear scene. Detector initialization also now validates tensor allocation and the supported RGB input contract before exposing a loaded session. Inference and unload share a per-session lock because both the native interpreter and input buffer are mutable.

## 2026-12-12 — Require explicit on-device Android speech recognition

PTT uses `createOnDeviceSpeechRecognizer` when Android API 31+ reports on-device recognition available. Older APIs or missing local recognition report unavailable. `EXTRA_PREFER_OFFLINE` alone is advisory and does not guarantee offline execution; this choice preserves the offline-only requirement at the cost of PTT availability on API 24–30 until a bundled local ASR engine is added.
