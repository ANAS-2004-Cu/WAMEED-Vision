# PRS v1.1 Baseline Summary — WAMEED-Vision

**Baseline Authority**: `Phase 0 PRS v1.1`, `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`, `Phase 3 Feasibility v1.2`, `Phase 4 Implementation Blueprint v1.1`.

## 1. Product Mission

WAMEED-Vision is an **offline-first, on-device assistive vision system** designed for blind and low-vision users. It provides real-time environmental awareness, obstacle and spatial-hazard alerting, personal object/place/consented-person memory, indoor guidance, and multi-turn conversational voice interaction without requiring cloud connectivity.

## 2. The 8 Core Systems

| # | System | Core Scope | Primary Traceability Anchors |
|---|--------|------------|------------------------------|
| 1 | **Camera & Sensor Acquisition** | Bounded live camera session lifecycle, IMU/motion sensing, permission & interruption recovery | `FR-001`, `FR-034`, `FR-059`, `FR-061`, `FR-067`, `AT-09`, `AT-13` |
| 2 | **Visual Perception & OCR** | Object detection, relative position, multi-frame tracking, scene relations, motion, on-demand OCR | `FR-002`–`FR-005`, `FR-009`, `FR-010`, `FR-062`, `SC-01`, `SC-04`, `SC-10` |
| 3 | **Spatial Reasoning & Safety Supervisor** | Walkable area detection, depth/distance + reliability, stairs/edges/overhead/glass hazards, critical hazard prioritization | `FR-006`–`FR-008`, `FR-011`, `FR-056`–`FR-058`, `SC-02`, `SC-03`, `AT-01`, `AT-02` |
| 4 | **Voice & Speech Policy** | Offline ASR & VAD (Egyptian Arabic, MSA, English), local TTS, barge-in, anti-flooding, multi-turn dialogue | `FR-038`–`FR-044`, `FR-065`, `SC-11`, `AT-07`, `AT-12` |
| 5 | **Personal Memory (Objects, People, Places)** | Multi-view object enrollment & freshness-aware search, closed-set consented people recognition, place descriptors & matching | `FR-019`–`FR-037`, `FR-053`–`FR-055`, `SC-05`–`SC-08`, `AT-03`–`AT-05` |
| 6 | **Indoor Navigation & Guidance** | Spatial map creation/saving, landmark recognition, user pose/heading estimation, uncertainty disclosure, rerouting | `FR-012`–`FR-018`, `SC-09`, `AT-06` |
| 7 | **Tool-Orchestrated Agent** | Intent analysis, least-privilege tool selection, bounded parallel/sequential execution, result fusion & validation | `FR-045`–`FR-049`, `FR-052`, `SC-11`, `ADR-013` |
| 8 | **Coordination, Persistence & Resource Governance** | Event routing, freshness & completeness gating, task/resource scheduling, thermal/memory throttling, encrypted local storage | `FR-050`, `FR-051`, `FR-060`, `FR-063`, `FR-064`, `FR-066`, `AT-08`, `AT-10`, `AT-14` |

## 3. Priority Tiers (`P0`–`P4`)

| Priority | Classification | Baseline Scope |
|----------|----------------|----------------|
| **P0** | **Critical Safety & Core Accessibility** | Environment description (`SC-01`), obstacle detection (`SC-02`), spatial hazards (`SC-03`), P0 voice dialogue (`SC-11`), critical failure/ambiguity/pressure handling (`SC-12`), offline operation (`FR-060`). |
| **P1** | **Core Mobility & Reading** | Moving vs static object differentiation (`SC-04`), building exploration & incremental place memory (`SC-09`), on-demand OCR/text reading (`SC-10`). |
| **P2** | **Personal Continuity & Memory** | Personal object registration & freshness-aware search (`SC-05`, `SC-06`), known place saving & recognition (`SC-08`). |
| **P3** | **High-Sensitivity Consented Capabilities** | Consented closed-set person registration & recognition (`SC-07`) with strict profile isolation, consent revocation, and coordinated multi-store deletion. |
| **P4** | **Deferred / Post-Baseline Optimizations** | Hardware accelerator specialization (GPU/NPU delegation after CPU baseline parity under `ADR-006`) and extended multi-tier device tuning (`P3-OD-08`). |

## 4. Non-Negotiable Safety Invariants

1. **No unsupported confirmation (`FR-056`)**: The system MUST NEVER confirm clear path, identity, or object presence without fresh, sufficient supporting evidence.
2. **Explicit uncertainty over false certainty (`FR-018`, `AT-02`, `SafetyDecisionState`)**: Depth, distance, localization, and recognition uncertainty MUST be surfaced explicitly; `SafetyDecisionState` MUST NOT collapse to `isSafe: Boolean`.
3. **Stale evidence rejection (`FR-057`, `FR-066`)**: Expired or stale spatial/perception outputs MUST be invalidated and NEVER acted upon as live truth.
4. **Critical hazard precedence (`FR-050`, `FR-058`)**: Spatial safety hazards preempt normal conversational dialogue and background tasks.
5. **Safety independence (`ADR-004`, `ADR-013`)**: The Safety Supervisor is strictly independent of Agent/LLM reasoning and tool authority.
6. **Fail-safe degradation (`FR-051`, `FR-052`, `FR-059`)**: Camera/mic revocation, runtime failure, or thermal/memory pressure MUST degrade gracefully without crashing.

## 5. Reference Device & Memory Budget

- **Reference Device Role**: **Samsung Galaxy A23** serves as the baseline reference target for CPU-first execution (`ADR-006`). No ARCore Depth API availability is assumed on Galaxy A23 (`P3-OD-02`). Additional Economic, Mid-range, and High-end tiers remain tracked under `P3-OD-08`.
- **Memory Ceiling (`ADR-012`)**:
  - **Steady-state target**: **800 MB**
  - **Operational safety margin**: **+200 MB**
  - **Hard RAM ceiling**: **1 GB (1024 MB)** — PSS, RSS, Native heap, and Graphics memory MUST be measured and reported separately.
