# ADR-004: Strict Separation of Perception, Spatial Reasoning, Safety Supervisor, and Speech Policy

- **Status**: `Approved`
- **Baseline Authority**: `Phase 1 Architecture v1.2`, `Phase 2 Detailed Design v1.3`

## Context
An assistive vision system must never allow conversational LLM/Agent reasoning or speech output logic to override, delay, or suppress physical hazard detection and safety alerting.

## Decision
Enforce strict separation between **Perception**, **Spatial Reasoning**, **Safety Supervisor**, and **Speech Policy**, keeping the **Safety Supervisor strictly independent of Agent/LLM authority**.

## Consequences
- Critical hazards (`SC-02`, `SC-03`, `FR-058`) preempt normal voice dialogue (`P2-INT-003`) directly via deterministic spatial-safety rules.
- `SafetyDecisionState` remains pure domain state without `isSafe: Boolean` collapse (`FR-056`).
