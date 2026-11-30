# ADR-0015: Store selected-job launch claims on trigger events

- Status: Accepted
- Date: 2026-11-30

## Context

The control plane can launch a selected job from either a schedule or a manual trigger. Those paths need one atomic arbitration boundary, while every accepted, suppressed, blocked, and recovered request must remain visible as operational history. A separate active-run table would require coordinating claim state with the trigger-event audit row.

## Decision

Store the selected-job launch claim and attempt lifecycle on the persisted trigger-event row. Under the default `SKIP_IF_RUNNING` policy, atomically claim the normalized selected job key before starting a worker; retain blocked and duplicate requests as separate trigger events. Keep unresolved `IN_PROGRESS` claims across control-plane restarts and release them only on observed worker completion or explicit operator recovery after confirmation that the worker stopped.

Direct selected-job executions and external launchers remain outside this control-plane claim unless they publish matching control-plane run state. The `ALLOW` policy remains available when active-run arbitration is intentionally disabled.

## Consequences

### Positive

- One retained event row provides both the trigger audit and launch-attempt lifecycle.
- A selected-job uniqueness constraint can arbitrate control-plane launch claims across trigger origins and instances sharing the persistence store.
- Duplicate, blocked, completed, failed, and recovered attempts remain inspectable without a second ledger.

### Negative

- Claim lifecycle, trigger-history retention, and audit-row indexing share one schema and operational lifecycle.
- Unknown worker outcomes fail closed and require explicit operator intervention; automatic expiry is intentionally not used.
- Vendor-specific uniqueness enforcement and migration behavior require explicit verification.

## Alternatives considered

- Use a separate active-run guard table and coordinate it transactionally with trigger events.
- Keep claims in process memory, which cannot coordinate control-plane instances or survive restarts.
- Expire claims automatically after a timeout, which could permit a second worker while the original is still running.

## Notes

The trigger-event ledger and selected-job active uniqueness constraint ship together in the MySQL and SQL Server V2 migrations. Existing development databases with an earlier V2 checksum require the documented disposable-schema reset; retained installations need a separately planned forward migration.
