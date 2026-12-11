# ADR-009: Bounded Latest-Frame Processing for Live Queue + Independent Snapshot Leases

- **Status**: `Approved`
- **Baseline Authority**: `Phase 2 Detailed Design v1.3`

## Context
Live safety/perception cannot tolerate unbounded frame backlog buildup, while on-demand requests (OCR `FR-010`, object registration `FR-019`) require high-resolution frames without blocking live frames.

## Decision
Use **bounded latest-frame processing** for the continuous live awareness queue (dropping/replacing superseded frames per `AT-10`) paired with **independent snapshot leases** for on-demand tasks.

## Consequences
- Prevents memory bloat and stale-frame lag under load (`FR-061`, `AT-10`, `AT-14`).
- Keeps live safety perception responsive during on-demand OCR or memory capture.
