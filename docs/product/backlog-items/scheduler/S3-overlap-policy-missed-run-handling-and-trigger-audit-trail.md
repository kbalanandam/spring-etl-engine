# S3 - Add overlap policy, missed-run handling, and basic trigger audit trail

## Summary

Add the next scheduler-credibility slice after basic schedule definitions so native scheduling can explain overlap decisions, missed-run behavior, and trigger history.

## Current board status

- Epic: **[Epic S](../../epics/scheduler/epic-s-scheduling-and-control-plane.md)**
- Priority: **P1**
- Status: **In Progress**
- Milestone: **M3**
- Dependency: **S1, S2, F1**
- Target release: **1.11.0**

> Keep these fields synchronized with the row in [`product-backlog.md`](../../product-backlog.md). The execution board remains the canonical source for changing status values.

Use the linked `Epic` entry above to navigate to the shared epic-level product context for this backlog item.

## Problem

A native scheduler is not enterprise-credible if it cannot explain what happens when runs overlap, a scheduled time is missed, or operators need a trigger history.

## Goal

Define overlap policy, missed-run handling, and basic trigger audit behavior for the control-plane direction.

## Scope

- overlap policy options
- missed-run handling rules
- basic trigger audit trail
- selected-job-wide active-run arbitration across scheduler and manual control-plane launch paths
- explicit operator recovery for stale launch claims, without automatic expiry

## Out of scope

- full persisted control-plane schema implementation by itself
- worker runtime redesign
- transport-specific trigger behavior

## Proposed approach

Treat S3 as the first scheduler-governance slice after S2, and keep it aligned with F1 restart semantics rather than inventing recovery behavior independently.

### Phase-1 governance baseline (current)

The first S3 baseline keeps existing scheduler behavior as the default while making policy choices explicit:

- overlap policy is now explicit with `controlplane.scheduler.overlap-policy`
  - `ALLOW` (default): process all resolved due instants for the tick (subject to missed-run policy)
  - `SERIALIZE`: process only one due instant per schedule per tick to drain backlog gradually
- missed-run policy remains explicit with `controlplane.scheduler.missed-run-policy`
  - `SKIP` (default): evaluate only the latest due instant within the active lookback window
  - `CATCH_UP_ONCE`: advance to one latest due instant after `lastAcceptedDueAt`
  - `CATCH_UP_ALL`: drain all due instants after `lastAcceptedDueAt` within bounded iteration limits
- trigger audit trail remains on the accepted-trigger path with schedule-origin metadata (`scheduleId`, `reason`, `requestedBy`) and dedup through `lastAcceptedDueAt`

This shipped baseline governs due-instant evaluation only; the `1.11.0` follow-on adds run-state-aware launch governance.

### Phase-2 run-state governance (`1.11.0` target)

- Add `controlplane.job-launch.active-run-policy=SKIP_IF_RUNNING|ALLOW`, defaulting to `SKIP_IF_RUNNING`. Keep the existing `overlap-policy` and `missed-run-policy` semantics unchanged.
- Treat the normalized selected job key as the conflict scope across all control-plane trigger origins and schedules. A running manual launch blocks scheduled launches and vice versa.
- Atomically claim the selected-job launch slot on the persisted trigger-event row before starting a worker. Retain each request and transition its launch status when the worker finishes, fails to start, or is blocked rather than creating a separate claim table.
- For a scheduled due instant that encounters an active claim, record `SKIPPED_OVERLAP` and consume that due instant; later occurrences continue under the configured missed-run policy. For manual trigger-now, record `ALREADY_RUNNING` and reject immediately. Neither path queues a launch.
- Preserve `IN_PROGRESS` trigger events across control-plane restarts. A claim with no live worker completion signal remains blocking until an explicit operator recovery action marks it `ABORTED`; do not auto-expire claims.
- Retain launch-attempt outcomes as `NOT_STARTED`, `IN_PROGRESS`, `SUCCEEDED`, `BLOCKED`, `FAILED`, or `ABORTED`; enforce at most one active claim per selected job while retaining completed and blocked events for audit.
- Record each duplicate-suppressed request as a distinct visible event with `decision_status=DUPLICATE_SUPPRESSED`, `launch_status=NOT_STARTED`, and a reference to the original event.
- Expose request decision and launch lifecycle separately in trigger-event API responses and job/schedule detail UI; do not prune retained trigger history in application code.
- Keep the boundary explicit: only launches visible to the shared control-plane persistence layer participate. Direct ETL and external launches remain valid but cannot be coordinated unless they publish matching control-plane run state.

## Operator / runtime impact

- operators gain clearer scheduling decisions and auditability
- schedule behavior becomes more predictable during contention or downtime
- future control-plane persistence has clearer semantics to encode

## Acceptance criteria

- [x] overlap policy options are defined clearly
- [x] missed-run behavior is documented and observable
- [x] a basic trigger audit trail exists or is explicitly defined for the first native scheduler slice
- [x] selected-job-wide active-run claims prevent concurrent control-plane launches across trigger origins
- [x] overlapping scheduled and manual requests receive durable, distinguishable audit decisions
- [x] completed, blocked, failed, and operator-aborted launch attempts remain retained with their status and outcome details
- [x] duplicate-suppressed requests are retained as separate events and shown with their decision and launch statuses in the UI
- [x] active claims survive control-plane restart and require explicit recovery when worker completion is unknown
- [x] direct ETL execution remains independent and existing due-instant policy behavior is preserved

## Related docs

- [`Product backlog`](../../product-backlog.md)
- [`Control-plane worker boundary`](../../../architecture/control-plane/control-plane-worker-boundary.md)
- [`Scheduler architecture direction`](../../../architecture/control-plane/scheduler-architecture-direction.md)
- [`Control-plane operational data model`](../../../architecture/control-plane/control-plane-operational-data-model.md)
- [`ADR-0015: Store selected-job launch claims on trigger events`](../../../adr/control-plane/0015-store-selected-job-launch-claims-on-trigger-events.md)

## Implementation notes

S3 depends on F1, now closed with the rerun-only boundary. This follow-on adds launch arbitration only; it does not add checkpoint resume, queueing, or automatic stale-claim expiry.

The shipped phase-1 baseline keeps tick-time due-instant governance separate from this run-state policy.

## Status notes

Phase-1 baseline is shipped: overlap and missed-run policies are now explicit with safe defaults that preserve prior behavior.

Phase-2 implementation is active for release `1.11.0`, after closure of F1 and the product-grade persistence lane (`R2` -> `R5`).

Pre-release evidence: selected-job launch service tests verify both directions of scheduled/manual contention and distinct `SKIPPED_OVERLAP` versus `ALREADY_RUNNING` decisions. Live MySQL requests verified schedule-origin launch then manual contention (`ALREADY_RUNNING` / `BLOCKED`), and manual launch then schedule-detail trigger-now contention (`ALREADY_RUNNING` / `BLOCKED`). The schedule-detail trigger-now action is operator initiated; actual scheduled due-instant conflicts use `SKIPPED_OVERLAP` on the scheduler tick path. MySQL also confirmed duplicate trigger-now requests are retained as separate events, with the second event marked `DUPLICATE_SUPPRESSED` / `NOT_STARTED` and linked to the accepted event. A live restart-recovery check confirmed an `IN_PROGRESS` MySQL claim survived control-plane restart, blocked a subsequent request as `ALREADY_RUNNING` / `BLOCKED`, and was explicitly recovered to `ABORTED` after confirming the worker process had exited. MySQL trigger history retains `SUCCEEDED`, `BLOCKED`, `FAILED`, and `ABORTED` outcomes with launch messages; the live Job Detail and Schedule Detail pages rendered those statuses, and Job Detail showed the duplicate warning, `NOT_STARTED` state, and original-event link. UI helper smoke tests passed (`npm run test:operator-ui-smoke`: 84 passed). `powershell.exe -ExecutionPolicy Bypass -File .\scripts\generate-verification-report.ps1` passed 878 tests with no failures, plus positive and expected-negative smoke checks and all three persistence parity modes; the report also records the control-plane-disabled fallback lane passing. Existing scheduler policy/service tests in the full suite cover due-instant policy behavior.

All S3 acceptance criteria have local implementation and verification evidence. Schedule detail history is intentionally schedule-linked only; manual job-level events are visible in that job's trigger history. Keep the product item In Progress until this branch is merged and the release change is integrated.

### Trade-off Snapshot

The active claim and its lifecycle remain on the trigger-event row rather than in a separate guard table. This keeps every accepted, blocked, duplicate, and recovered request in one audit ledger and lets the active-job uniqueness constraint arbitrate claims transactionally. The trade-off is that claim recovery and trigger-history retention share that table's lifecycle and indexing concerns; claims are therefore not auto-expired and must be released through worker completion or explicit operator recovery.
