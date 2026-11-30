package com.etl.controlplane.triggers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC-backed trigger-event registry for durable control-plane trigger history.
 */
@Repository
@ConditionalOnProperty(name = "controlplane.triggers.persistence.mode", havingValue = "jdbc")
public class JdbcTriggerEventRegistry implements TriggerEventRegistry {
	private static final List<TriggerSourceSeed> TRIGGER_SOURCE_SEEDS = List.of(
			new TriggerSourceSeed(1L, "MANUAL", "Manual", "Ad hoc operator or API-triggered launch"),
			new TriggerSourceSeed(2L, "SCHEDULE", "Schedule", "Native scheduler-origin launch"),
			new TriggerSourceSeed(3L, "EVENT", "Event", "File watcher or external event-origin launch")
	);

	private final JdbcTemplate jdbcTemplate;
	private final boolean sqlServerDialect;
	private final String auditActor;

	@Autowired
	public JdbcTriggerEventRegistry(JdbcTemplate jdbcTemplate,
	                                @Value("${controlplane.db.vendor:mysql}") String dbVendor,
	                                @Value("${spring.application.name:spring-etl-engine}") String applicationName) {
		this.jdbcTemplate = jdbcTemplate;
		this.sqlServerDialect = isSqlServerVendor(dbVendor);
		this.auditActor = resolveAuditActor(applicationName);
		initializeSchema();
	}

	public JdbcTriggerEventRegistry(JdbcTemplate jdbcTemplate, int retentionPerJob) {
		this(jdbcTemplate, "mysql", "spring-etl-engine");
	}

	public JdbcTriggerEventRegistry(JdbcTemplate jdbcTemplate, int ignoredRetention, String dbVendor, String applicationName) {
		this(jdbcTemplate, dbVendor, applicationName);
	}

	@Override
	public TriggerEventView recordAccepted(String jobKey, String reason, String requestedBy, String message) {
		return recordAcceptedInternal(null, "MANUAL", jobKey, reason, requestedBy, message);
	}

	@Override
	public TriggerEventView recordAcceptedForSchedule(String scheduleId, String jobKey, String reason, String requestedBy, String message) {
		return recordAcceptedInternal(scheduleId, "SCHEDULE", jobKey, reason, requestedBy, message);
	}

	@Override
	public TriggerEventView recordDuplicateSuppressed(String scheduleId, String jobKey, String reason, String requestedBy,
	                                                  String message, String duplicateOfTriggerEventId) {
		return recordAcceptedInternal(scheduleId, scheduleId == null ? "MANUAL" : "SCHEDULE", jobKey, reason, requestedBy,
				message, "DUPLICATE_SUPPRESSED", duplicateOfTriggerEventId);
	}

	@Override
	public boolean updateDecision(String triggerEventId, String decisionStatus, String message) {
		String normalizedId = normalize(triggerEventId);
		if (normalizedId.isBlank()) {
			return false;
		}
		return jdbcTemplate.update("""
				update controlplane_trigger_event
				set decision_status = ?, message = ?, updated_at = ?, updated_by = ?
				where trigger_event_id = ?
				""",
				normalize(decisionStatus),
				message,
				Timestamp.from(Instant.now()),
				auditActor,
				normalizedId
		) > 0;
	}

	@Override
	public boolean tryAcquire(String selectedJobKey, String triggerEventId, String claimId, Instant claimedAt, boolean enforceActiveRun) {
		String key = normalize(selectedJobKey);
		String eventId = normalize(triggerEventId);
		String normalizedClaimId = normalize(claimId);
		if (key.isBlank() || eventId.isBlank() || normalizedClaimId.isBlank() || claimedAt == null) {
			return false;
		}
		Timestamp now = Timestamp.from(claimedAt);
		try {
			return jdbcTemplate.update("""
					update controlplane_trigger_event
					set launch_status = ?, claim_id = ?, active_run_guard_enabled = ?, launch_started_at = ?,
					    launch_completed_at = null, worker_pid = null, worker_exit_code = null,
					    launch_message = null, updated_at = ?, updated_by = ?
					where trigger_event_id = ? and lower(job_key) = ? and launch_status = ?
					""",
					LaunchStatus.IN_PROGRESS.name(), normalizedClaimId, enforceActiveRun, now, now, auditActor,
					eventId, key.toLowerCase(Locale.ROOT), LaunchStatus.NOT_STARTED.name()) > 0;
		} catch (DuplicateKeyException ex) {
			if (enforceActiveRun && findActive(key).isPresent()) {
				return false;
			}
			throw ex;
		}
	}

	@Override
	public boolean recordLaunchBlocked(String selectedJobKey, String triggerEventId, String decisionStatus,
	                                  Instant attemptedAt, String message) {
		String key = normalize(selectedJobKey);
		String eventId = normalize(triggerEventId);
		if (key.isBlank() || eventId.isBlank() || attemptedAt == null) {
			return false;
		}
		Timestamp now = Timestamp.from(attemptedAt);
		return jdbcTemplate.update("""
				update controlplane_trigger_event
				set launch_status = ?, decision_status = ?, launch_completed_at = ?, launch_message = ?,
				    active_run_guard_enabled = ?, updated_at = ?, updated_by = ?
				where trigger_event_id = ? and lower(job_key) = ?
				  and launch_status in (?, ?)
				""",
				LaunchStatus.BLOCKED.name(), normalize(decisionStatus), now, message, false, now, auditActor,
				eventId, key.toLowerCase(Locale.ROOT), LaunchStatus.NOT_STARTED.name(), LaunchStatus.IN_PROGRESS.name()) > 0;
	}

	@Override
	public Optional<ActiveLaunch> findActive(String selectedJobKey) {
		String key = normalize(selectedJobKey);
		if (key.isBlank()) {
			return Optional.empty();
		}
		return jdbcTemplate.query("""
				select job_key, claim_id, trigger_event_id, launch_started_at, worker_pid
				from controlplane_trigger_event
				where lower(job_key) = ? and launch_status = ? and active_run_guard_enabled = ?
				order by trigger_event_pk desc
				""",
				rs -> rs.next() ? Optional.of(new ActiveLaunch(
						rs.getString("job_key"),
						rs.getString("claim_id"),
						rs.getString("trigger_event_id"),
						rs.getTimestamp("launch_started_at") == null ? null : rs.getTimestamp("launch_started_at").toInstant(),
						rs.getObject("worker_pid", Long.class)
				)) : Optional.empty(),
				key.toLowerCase(Locale.ROOT), LaunchStatus.IN_PROGRESS.name(), true);
	}

	@Override
	public boolean updateWorkerPid(String triggerEventId, String claimId, long workerPid) {
		Timestamp now = Timestamp.from(Instant.now());
		return jdbcTemplate.update("""
				update controlplane_trigger_event
				set worker_pid = ?, updated_at = ?, updated_by = ?
				where trigger_event_id = ? and claim_id = ? and launch_status = ?
				""",
				workerPid, now, auditActor, normalize(triggerEventId), normalize(claimId), LaunchStatus.IN_PROGRESS.name()) > 0;
	}

	@Override
	public boolean finishLaunch(String triggerEventId, String claimId, LaunchStatus status, Integer workerExitCode,
	                          String message, String updatedBy) {
		if (status != LaunchStatus.SUCCEEDED && status != LaunchStatus.FAILED && status != LaunchStatus.ABORTED) {
			return false;
		}
		Timestamp now = Timestamp.from(Instant.now());
		String actor = normalize(updatedBy).isBlank() ? auditActor : normalize(updatedBy);
		return jdbcTemplate.update("""
				update controlplane_trigger_event
				set launch_status = ?, launch_completed_at = ?, worker_exit_code = ?, launch_message = ?,
				    updated_at = ?, updated_by = ?
				where trigger_event_id = ? and claim_id = ? and launch_status = ?
				""",
				status.name(), now, workerExitCode, message, now, actor,
				normalize(triggerEventId), normalize(claimId), LaunchStatus.IN_PROGRESS.name()) > 0;
	}

	private TriggerEventView recordAcceptedInternal(String scheduleId,
	                                              String triggerOrigin,
	                                              String jobKey,
	                                              String reason,
	                                              String requestedBy,
	                                              String message) {
		return recordAcceptedInternal(scheduleId, triggerOrigin, jobKey, reason, requestedBy, message, "ACCEPTED", null);
	}

	private TriggerEventView recordAcceptedInternal(String scheduleId,
	                                              String triggerOrigin,
	                                              String jobKey,
	                                              String reason,
	                                              String requestedBy,
	                                              String message,
	                                              String decisionStatus,
	                                              String duplicateOfTriggerEventId) {
		String normalizedJobKey = normalize(jobKey);
		String normalizedScheduleId = normalizeScheduleId(scheduleId);
		String normalizedReason = normalize(reason);
		String normalizedRequestedBy = normalize(requestedBy);
		Long schedulePk = resolveSchedulePk(normalizedScheduleId);
		String normalizedTriggerSourceCode = normalizeTriggerSourceCode(triggerOrigin, schedulePk, null);
		Long triggerSourcePk = resolveTriggerSourcePk(normalizedTriggerSourceCode);
		Long triggerEventPk = nextTriggerEventPk();
		Instant requestedAt = Instant.now();
		Timestamp requestedAtTimestamp = Timestamp.from(requestedAt);
		String triggerEventId = "te-" + UUID.randomUUID();
		String duplicateEventId = blankToNull(duplicateOfTriggerEventId);
		Long duplicateEventPk = duplicateEventId == null ? null : resolveTriggerEventPk(duplicateEventId);

		jdbcTemplate.update("""
				insert into controlplane_trigger_event (
					trigger_event_pk,
					trigger_source_pk,
					trigger_event_id,
					job_key,
					decision_status,
					reason,
					requested_by,
					requested_at,
					launched_run_pk,
					launched_run_id,
					message,
					trigger_origin,
					schedule_pk,
					external_origin_key,
					launch_status,
					claim_id,
					active_run_guard_enabled,
					worker_pid,
					launch_started_at,
					launch_completed_at,
					worker_exit_code,
					launch_message,
					duplicate_of_trigger_event_pk,
					duplicate_of_trigger_event_id,
					updated_at,
					created_by,
					updated_by
				) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				""",
				triggerEventPk,
				triggerSourcePk,
				triggerEventId,
				normalizedJobKey,
				decisionStatus,
				normalizedReason,
				normalizedRequestedBy,
				requestedAtTimestamp,
				null,
				null,
				message,
				triggerOrigin,
				schedulePk,
				null,
				LaunchStatus.NOT_STARTED.name(),
				null,
				false,
				null,
				null,
				null,
				null,
				null,
				duplicateEventPk,
				duplicateEventId,
				requestedAtTimestamp,
				auditActor,
				auditActor
		);

		return new TriggerEventView(
				triggerEventId,
				normalizedJobKey,
				decisionStatus,
				normalizedReason,
				normalizedRequestedBy,
				requestedAt,
				null,
				message,
				triggerOrigin,
				LaunchStatus.NOT_STARTED.name(),
				null,
				null,
				null,
				duplicateEventId,
				null,
				false
		);
	}

	@Override
	public List<TriggerEventView> listByJobKey(String jobKey, int limit) {
		return listByJobKey(jobKey, 0, limit);
	}

	@Override
	public List<TriggerEventView> listByJobKey(String jobKey, int offset, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		int safeOffset = Math.max(0, offset);
		if (sqlServerDialect) {
			return jdbcTemplate.query("""
					select trigger_event_pk, trigger_event_id, job_key, decision_status, reason, requested_by, requested_at, launched_run_id, message,
					       trigger_origin, schedule_pk, external_origin_key, launch_status, claim_id, active_run_guard_enabled, worker_pid, worker_exit_code,
					       launch_message, duplicate_of_trigger_event_id,
					       (select source_code from controlplane_trigger_source ts where ts.trigger_source_pk = controlplane_trigger_event.trigger_source_pk) as trigger_source_code
					from controlplane_trigger_event
					where job_key = ?
					order by trigger_event_pk desc
					offset ? rows fetch next ? rows only
					""",
					(rs, rowNum) -> toView(rs),
					normalize(jobKey),
					safeOffset,
					limit
			);
		}
		return jdbcTemplate.query("""
				select trigger_event_pk, trigger_event_id, job_key, decision_status, reason, requested_by, requested_at, launched_run_id, message,
				       trigger_origin, schedule_pk, external_origin_key, launch_status, claim_id, active_run_guard_enabled, worker_pid, worker_exit_code,
				       launch_message, duplicate_of_trigger_event_id,
				       (select source_code from controlplane_trigger_source ts where ts.trigger_source_pk = controlplane_trigger_event.trigger_source_pk) as trigger_source_code
				from controlplane_trigger_event
				where job_key = ?
				order by trigger_event_pk desc
				limit ? offset ?
				""",
				(rs, rowNum) -> toView(rs),
				normalize(jobKey),
				limit,
				safeOffset
		);
	}

	@Override
	public long countByJobKey(String jobKey) {
		Long value = jdbcTemplate.queryForObject(
				"select count(*) from controlplane_trigger_event where job_key = ?",
				Long.class,
				normalize(jobKey)
		);
		return value == null ? 0L : value;
	}

	@Override
	public List<TriggerEventView> listByScheduleId(String scheduleId, int limit) {
		return listByScheduleId(scheduleId, 0, limit);
	}

	@Override
	public List<TriggerEventView> listByScheduleId(String scheduleId, int offset, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		String normalizedScheduleId = normalizeScheduleId(scheduleId);
		if (normalizedScheduleId.isBlank()) {
			return List.of();
		}
		int safeOffset = Math.max(0, offset);
		Long schedulePk = resolveSchedulePk(normalizedScheduleId);
		if (schedulePk == null) {
			return List.of();
		}
		if (sqlServerDialect) {
			return jdbcTemplate.query("""
					select trigger_event_pk, trigger_event_id, job_key, decision_status, reason, requested_by, requested_at, launched_run_id, message,
					       trigger_origin, schedule_pk, external_origin_key, launch_status, claim_id, active_run_guard_enabled, worker_pid, worker_exit_code,
					       launch_message, duplicate_of_trigger_event_id,
					       (select source_code from controlplane_trigger_source ts where ts.trigger_source_pk = controlplane_trigger_event.trigger_source_pk) as trigger_source_code
					from controlplane_trigger_event
					where schedule_pk = ?
					order by trigger_event_pk desc
					offset ? rows fetch next ? rows only
					""",
					(rs, rowNum) -> toView(rs),
					schedulePk,
					safeOffset,
					limit
			);
		}
		return jdbcTemplate.query("""
						select trigger_event_pk, trigger_event_id, job_key, decision_status, reason, requested_by, requested_at, launched_run_id, message,
						       trigger_origin, schedule_pk, external_origin_key, launch_status, claim_id, active_run_guard_enabled, worker_pid, worker_exit_code,
						       launch_message, duplicate_of_trigger_event_id,
						       (select source_code from controlplane_trigger_source ts where ts.trigger_source_pk = controlplane_trigger_event.trigger_source_pk) as trigger_source_code
						from controlplane_trigger_event
						where schedule_pk = ?
						order by trigger_event_pk desc
						limit ? offset ?
						""",
						(rs, rowNum) -> toView(rs),
						schedulePk,
						limit,
						safeOffset
		);
	}

	@Override
	public long countByScheduleId(String scheduleId) {
		String normalizedScheduleId = normalizeScheduleId(scheduleId);
		if (normalizedScheduleId.isBlank()) {
			return 0L;
		}
		Long schedulePk = resolveSchedulePk(normalizedScheduleId);
		if (schedulePk == null) {
			return 0L;
		}
		Long value = jdbcTemplate.queryForObject(
				"""
				select count(*)
				from controlplane_trigger_event
				where schedule_pk = ?
				""",
				Long.class,
				schedulePk
		);
		return value == null ? 0L : value;
	}

	private TriggerEventView toView(java.sql.ResultSet rs) throws java.sql.SQLException {
		String launchedRunId = resolveLaunchedRunId(
				rs.getString("launched_run_id"),
				rs.getObject("trigger_event_pk", Long.class),
				rs.getString("trigger_event_id")
		);
		String normalizedTriggerOrigin = normalizeTriggerOrigin(
				rs.getString("trigger_origin"),
				rs.getString("trigger_source_code"),
				rs.getObject("schedule_pk", Long.class),
				rs.getString("external_origin_key")
		);
		return new TriggerEventView(
				rs.getString("trigger_event_id"),
				rs.getString("job_key"),
				rs.getString("decision_status"),
				rs.getString("reason"),
				rs.getString("requested_by"),
				rs.getTimestamp("requested_at").toInstant(),
				launchedRunId,
				rs.getString("message"),
				normalizedTriggerOrigin,
				rs.getString("launch_status"),
				rs.getObject("worker_pid", Long.class),
				rs.getObject("worker_exit_code", Integer.class),
				rs.getString("launch_message"),
				rs.getString("duplicate_of_trigger_event_id"),
				rs.getString("claim_id"),
				rs.getBoolean("active_run_guard_enabled")
		);
	}

	private String resolveLaunchedRunId(String existingLaunchedRunId, Long triggerEventPk, String triggerEventId) {
		String normalizedExisting = normalize(existingLaunchedRunId);
		String normalizedTriggerEventId = normalize(triggerEventId).toLowerCase(Locale.ROOT);
		if (triggerEventPk == null && normalizedTriggerEventId.isBlank()) {
			return normalizedExisting.isBlank() ? null : normalizedExisting;
		}
		try {
			String byTriggerId = resolveLaunchedRunIdByTriggerEventId(normalizedTriggerEventId);
			if (!normalize(byTriggerId).isBlank()) {
				return byTriggerId;
			}
			if (triggerEventPk != null) {
				String transitionalByPk = resolveLaunchedRunIdByTriggerEventPkOnly(triggerEventPk);
				if (!normalize(transitionalByPk).isBlank()) {
					return transitionalByPk;
				}
			}
			// Keep legacy column as a last-resort fallback when no authoritative link exists yet.
			return normalizedExisting.isBlank() ? null : normalizedExisting;
		} catch (org.springframework.dao.DataAccessException ignored) {
			return normalizedExisting.isBlank() ? null : normalizedExisting;
		}
	}

	private String resolveLaunchedRunIdByTriggerEventId(String normalizedTriggerEventId) {
		if (normalizedTriggerEventId.isBlank()) {
			return null;
		}
		String sql = """
				select rr.job_execution_id
				from controlplane_run_record rr
				where lower(trim(coalesce(rr.trigger_event_id, ''))) = ?
				order by case when rr.started_at is null then 1 else 0 end,
				         rr.started_at desc,
				         rr.job_execution_id desc
				""" + (sqlServerDialect ? " offset 0 rows fetch next 1 rows only" : " limit 1");
		return jdbcTemplate.query(sql,
				rs -> rs.next() ? toNormalizedLaunchedRunId(rs.getObject(1)) : null,
				normalizedTriggerEventId);
	}

	private String resolveLaunchedRunIdByTriggerEventPkOnly(Long triggerEventPk) {
		if (triggerEventPk == null) {
			return null;
		}
		String sql = """
				select rr.job_execution_id
				from controlplane_run_record rr
				where rr.trigger_event_pk = ?
				  and (rr.trigger_event_id is null or trim(rr.trigger_event_id) = '')
				order by case when rr.started_at is null then 1 else 0 end,
				         rr.started_at desc,
				         rr.job_execution_id desc
				""" + (sqlServerDialect ? " offset 0 rows fetch next 1 rows only" : " limit 1");
		return jdbcTemplate.query(sql,
				rs -> rs.next() ? toNormalizedLaunchedRunId(rs.getObject(1)) : null,
				triggerEventPk);
	}

	private String toNormalizedLaunchedRunId(Object value) {
		if (value == null) {
			return null;
		}
		String normalized = normalize(String.valueOf(value));
		return normalized.isBlank() ? null : normalized;
	}

	private Long resolveTriggerEventPk(String triggerEventId) {
		if (normalize(triggerEventId).isBlank()) {
			return null;
		}
		return jdbcTemplate.query(
				"select trigger_event_pk from controlplane_trigger_event where lower(trigger_event_id) = ?",
				rs -> rs.next() ? rs.getLong(1) : null,
				normalize(triggerEventId).toLowerCase(Locale.ROOT)
		);
	}

	private void initializeSchema() {
		ensurePkSequenceTable();
		createTableIfMissing("controlplane_trigger_source", """
				create table controlplane_trigger_source (
					trigger_source_pk bigint primary key,
					source_code varchar(50) not null unique,
					display_name varchar(100) not null,
					description varchar(300),
					is_active boolean not null,
					created_at timestamp not null,
					updated_at timestamp not null,
					created_by varchar(200),
					updated_by varchar(200)
				)
				""");
		ensureColumnExists("controlplane_trigger_source", "created_by", "varchar(200)");
		ensureColumnExists("controlplane_trigger_source", "updated_by", "varchar(200)");
		seedTriggerSourceMaster();
		createTableIfMissing("controlplane_trigger_event", """
				create table controlplane_trigger_event (
					trigger_event_pk bigint primary key,
					trigger_source_pk bigint,
					trigger_event_id varchar(80) not null unique,
					job_key varchar(200) not null,
					decision_status varchar(50) not null,
					reason varchar(200),
					requested_by varchar(200),
					requested_at timestamp not null,
					launched_run_pk bigint,
					launched_run_id varchar(80),
					message varchar(2000),
					trigger_origin varchar(50),
					schedule_pk bigint,
					external_origin_key varchar(200),
					launch_status varchar(20) default 'NOT_STARTED' not null,
					claim_id varchar(80),
					active_run_guard_enabled boolean default false not null,
					worker_pid bigint,
					launch_started_at timestamp,
					launch_completed_at timestamp,
					worker_exit_code int,
					launch_message varchar(2000),
					duplicate_of_trigger_event_pk bigint,
					duplicate_of_trigger_event_id varchar(80),
					updated_at timestamp,
					created_by varchar(200),
					updated_by varchar(200)
				)
				""");
		ensureColumnExists("controlplane_trigger_event", "trigger_source_pk", "bigint");
		ensureColumnExists("controlplane_trigger_event", "trigger_event_pk", "bigint");
		ensureColumnExists("controlplane_trigger_event", "launched_run_pk", "bigint");
		ensureColumnExists("controlplane_trigger_event", "schedule_pk", "bigint");
		ensureColumnExists("controlplane_trigger_event", "trigger_origin", "varchar(50)");
		ensureColumnExists("controlplane_trigger_event", "updated_at", "timestamp");
		ensureColumnExists("controlplane_trigger_event", "created_by", "varchar(200)");
		ensureColumnExists("controlplane_trigger_event", "updated_by", "varchar(200)");
		ensureColumnExists("controlplane_trigger_event", "launch_status", "varchar(20) default 'NOT_STARTED' not null");
		ensureColumnExists("controlplane_trigger_event", "claim_id", "varchar(80)");
		ensureColumnExists("controlplane_trigger_event", "active_run_guard_enabled", "boolean default false not null");
		ensureColumnExists("controlplane_trigger_event", "worker_pid", "bigint");
		ensureColumnExists("controlplane_trigger_event", "launch_started_at", "timestamp");
		ensureColumnExists("controlplane_trigger_event", "launch_completed_at", "timestamp");
		ensureColumnExists("controlplane_trigger_event", "worker_exit_code", "int");
		ensureColumnExists("controlplane_trigger_event", "launch_message", "varchar(2000)");
		ensureColumnExists("controlplane_trigger_event", "duplicate_of_trigger_event_pk", "bigint");
		ensureColumnExists("controlplane_trigger_event", "duplicate_of_trigger_event_id", "varchar(80)");
		ensureGeneratedActiveKeyExists();
		backfillTriggerOrigin();
		backfillTriggerSourcePk();
		backfillLaunchedRunPk();
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_pk",
				"create unique index idx_trigger_event_pk on controlplane_trigger_event (trigger_event_pk)");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_job_time",
				"create index idx_trigger_event_job_time on controlplane_trigger_event (job_key, requested_at)");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_origin",
				"create index idx_trigger_event_origin on controlplane_trigger_event (trigger_origin, requested_at)");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_source_pk",
				"create index idx_trigger_event_source_pk on controlplane_trigger_event (trigger_source_pk, requested_at)");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_schedule_pk_time",
				"create index idx_trigger_event_schedule_pk_time on controlplane_trigger_event (schedule_pk, requested_at)");
		dropIndexIfPresent("controlplane_trigger_event", "idx_trigger_event_schedule_time");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_launched_run_pk",
				"create index idx_trigger_event_launched_run_pk on controlplane_trigger_event (launched_run_pk, requested_at)");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_launched_run_id",
				"create index idx_trigger_event_launched_run_id on controlplane_trigger_event (launched_run_id, requested_at)");
		createIndexIfMissing("controlplane_trigger_event", "uk_trigger_event_claim_id",
				"create unique index uk_trigger_event_claim_id on controlplane_trigger_event (claim_id)"
						+ (sqlServerDialect ? " where claim_id is not null" : ""));
		createIndexIfMissing("controlplane_trigger_event", "uk_trigger_event_active_job",
				"create unique index uk_trigger_event_active_job on controlplane_trigger_event (active_selected_job_key)");
		createIndexIfMissing("controlplane_trigger_event", "idx_trigger_event_job_launch_time",
				"create index idx_trigger_event_job_launch_time on controlplane_trigger_event (job_key, launch_started_at)");
	}

	private void ensureGeneratedActiveKeyExists() {
		Boolean columnExists = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
			try (java.sql.ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, null, null)) {
				while (columns.next()) {
					if ("controlplane_trigger_event".equalsIgnoreCase(columns.getString("TABLE_NAME"))
							&& "active_selected_job_key".equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
						return true;
					}
				}
				return false;
			}
		});
		if (!Boolean.TRUE.equals(columnExists)) {
			String definition = sqlServerDialect
					? "active_selected_job_key as (case when launch_status = 'IN_PROGRESS' and active_run_guard_enabled = 1 then job_key else null end) persisted"
					: "active_selected_job_key varchar(200) as (case when launch_status = 'IN_PROGRESS' and active_run_guard_enabled = true then job_key else null end)";
			jdbcTemplate.execute("alter table controlplane_trigger_event add " + definition);
		}
	}

	private void createIndexIfMissing(String tableName, String indexName, String createIndexSql) {
		Boolean exists = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
			try (java.sql.ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), null, tableName, false, false)) {
				while (indexes.next()) {
					String existingIndexName = indexes.getString("INDEX_NAME");
					if (existingIndexName != null && indexName.equalsIgnoreCase(existingIndexName)) {
						return true;
					}
				}
				return false;
			}
		});
		if (!Boolean.TRUE.equals(exists)) {
			try {
				jdbcTemplate.execute(createIndexSql);
			} catch (DataAccessException exception) {
				if (!isExistingIndexCreationFailure(exception, indexName)) {
					throw exception;
				}
			}
		}
	}

	private boolean isExistingIndexCreationFailure(DataAccessException exception, String indexName) {
		Throwable current = exception;
		while (current != null) {
			if (current instanceof java.sql.SQLException sqlException) {
				String sqlState = sqlException.getSQLState();
				int errorCode = sqlException.getErrorCode();
				String message = sqlException.getMessage();
				if ("42S11".equals(sqlState)
						|| "42710".equals(sqlState)
						|| errorCode == 42111
						|| (message != null
						&& message.toLowerCase(Locale.ROOT).contains("already exists")
						&& message.toLowerCase(Locale.ROOT).contains(indexName.toLowerCase(Locale.ROOT)))) {
					return true;
				}
			}
			current = current.getCause();
		}
		return false;
	}

	private void createTableIfMissing(String tableName, String createTableSql) {
		Boolean exists = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
			java.sql.DatabaseMetaData metadata = connection.getMetaData();
			try (java.sql.ResultSet exact = metadata.getTables(connection.getCatalog(), null, tableName, new String[]{"TABLE"})) {
				if (exact.next()) {
					return true;
				}
			}
			try (java.sql.ResultSet scanned = metadata.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE"})) {
				while (scanned.next()) {
					String existingTableName = scanned.getString("TABLE_NAME");
					if (existingTableName != null && tableName.equalsIgnoreCase(existingTableName)) {
						return true;
					}
				}
				return false;
			}
		});
		if (!Boolean.TRUE.equals(exists)) {
			jdbcTemplate.execute(adaptDdlForDialect(createTableSql));
		}
	}

	private String adaptDdlForDialect(String sql) {
		if (!sqlServerDialect) {
			return sql;
		}
		return sql
				.replaceAll("(?i)\\bboolean\\b", "bit")
				.replaceAll("(?i)\\btimestamp\\b", "datetime2");
	}

	private void dropIndexIfPresent(String tableName, String indexName) {
		Boolean exists = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
			try (java.sql.ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), null, tableName, false, false)) {
				while (indexes.next()) {
					String existingIndexName = indexes.getString("INDEX_NAME");
					if (existingIndexName != null && indexName.equalsIgnoreCase(existingIndexName)) {
						return true;
					}
				}
				return false;
			}
		});
		if (!Boolean.TRUE.equals(exists)) {
			return;
		}
		try {
			jdbcTemplate.execute("drop index " + indexName + " on " + tableName);
		} catch (org.springframework.dao.DataAccessException ignored) {
			// Keep startup resilient across dialect differences during bridge cleanup.
		}
	}


	private void ensureColumnExists(String tableName, String columnName, String columnDefinition) {
		Boolean columnExists = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) connection -> {
			try (java.sql.Statement statement = connection.createStatement();
			     java.sql.ResultSet resultSet = statement.executeQuery("select * from " + tableName + " where 1 = 0")) {
				java.sql.ResultSetMetaData metadata = resultSet.getMetaData();
				for (int index = 1; index <= metadata.getColumnCount(); index++) {
					if (columnName.equalsIgnoreCase(metadata.getColumnName(index))) {
						return true;
					}
				}
				return false;
			}
		});
		if (Boolean.FALSE.equals(columnExists)) {
			String addClause = sqlServerDialect ? " add " : " add column ";
			jdbcTemplate.execute("alter table " + tableName + addClause + columnName + " " + adaptDdlForDialect(columnDefinition));
		}
	}

	// SQLite bridge migrations were removed; active schema lifecycle is MySQL/SQL Server focused.

	private void backfillTriggerOrigin() {
		Timestamp now = Timestamp.from(Instant.now());
		jdbcTemplate.update("""
				update controlplane_trigger_event
				set trigger_origin = 'SCHEDULE', updated_at = ?, updated_by = ?
				where (trigger_origin is null or trim(trigger_origin) = '')
				  and schedule_pk is not null
				""", now, auditActor);
		jdbcTemplate.update("""
				update controlplane_trigger_event
				set trigger_origin = 'EVENT', updated_at = ?, updated_by = ?
				where (trigger_origin is null or trim(trigger_origin) = '')
				  and (external_origin_key is not null and trim(external_origin_key) <> '')
				""", now, auditActor);
		jdbcTemplate.update("""
				update controlplane_trigger_event
				set trigger_origin = 'MANUAL', updated_at = ?, updated_by = ?
				where trigger_origin is null or trim(trigger_origin) = ''
				""", now, auditActor);
	}

	private void backfillTriggerSourcePk() {
		Timestamp now = Timestamp.from(Instant.now());
		jdbcTemplate.update("""
				update controlplane_trigger_event
				set trigger_source_pk = (
					select ts.trigger_source_pk
					from controlplane_trigger_source ts
					where ts.source_code = upper(trim(controlplane_trigger_event.trigger_origin))
				),
				updated_at = ?,
				updated_by = ?
				where trigger_source_pk is null
				  and trigger_origin is not null
				  and trim(trigger_origin) <> ''
				  and exists (
					select 1
					from controlplane_trigger_source ts
					where ts.source_code = upper(trim(controlplane_trigger_event.trigger_origin))
				  )
				""", now, auditActor);
		jdbcTemplate.update("""
				update controlplane_trigger_event
				set trigger_source_pk = (
					select ts.trigger_source_pk
					from controlplane_trigger_source ts
					where ts.source_code = (
						case
							when schedule_pk is not null then 'SCHEDULE'
							when (external_origin_key is not null and trim(external_origin_key) <> '') then 'EVENT'
							else 'MANUAL'
						end
					)
					),
				updated_at = ?,
				updated_by = ?
				where trigger_source_pk is null
				""", now, auditActor);
	}
	private void seedTriggerSourceMaster() {
		Timestamp now = Timestamp.from(Instant.now());
		for (TriggerSourceSeed seed : TRIGGER_SOURCE_SEEDS) {
			int updated = jdbcTemplate.update("""
					update controlplane_trigger_source
					set display_name = ?,
					    description = ?,
					    is_active = ?,
					    updated_at = ?,
					    updated_by = ?
					where source_code = ?
					""",
					seed.displayName(),
					seed.description(),
					1,
					now,
					auditActor,
					seed.sourceCode()
			);
			if (updated > 0) {
				continue;
			}
			try {
				jdbcTemplate.update("""
						insert into controlplane_trigger_source (
							trigger_source_pk,
							source_code,
							display_name,
							description,
							is_active,
							created_at,
							updated_at,
							created_by,
							updated_by
						) values (?, ?, ?, ?, ?, ?, ?, ?, ?)
						""",
						seed.triggerSourcePk(),
						seed.sourceCode(),
						seed.displayName(),
						seed.description(),
						1,
						now,
						now,
						auditActor,
						auditActor
				);
			} catch (DuplicateKeyException ignored) {
				jdbcTemplate.update("""
						update controlplane_trigger_source
						set display_name = ?,
						    description = ?,
						    is_active = ?,
						    updated_at = ?,
						    updated_by = ?
						where source_code = ?
						""",
						seed.displayName(),
						seed.description(),
						1,
						now,
						auditActor,
						seed.sourceCode()
				);
			}
		}
	}

	private Long resolveTriggerSourcePk(String triggerSourceCode) {
		String normalizedCode = normalize(triggerSourceCode).toUpperCase(Locale.ROOT);
		if (normalizedCode.isBlank()) {
			return null;
		}
		try {
			return jdbcTemplate.query(
					"select trigger_source_pk from controlplane_trigger_source where source_code = ?",
					rs -> rs.next() ? rs.getObject(1, Long.class) : null,
					normalizedCode
			);
		} catch (org.springframework.dao.DataAccessException ignored) {
			return null;
		}
	}

	private void backfillLaunchedRunPk() {
		try {
			List<LaunchedRunPkBackfillCandidate> candidates = jdbcTemplate.query("""
					select trigger_event_pk, trigger_event_id, launched_run_id
					from controlplane_trigger_event
					where launched_run_pk is null
					  and launched_run_id is not null
					  and trim(launched_run_id) <> ''
					""", (rs, rowNum) -> new LaunchedRunPkBackfillCandidate(
					rs.getObject("trigger_event_pk", Long.class),
					rs.getString("trigger_event_id"),
					rs.getString("launched_run_id")
			));
			for (LaunchedRunPkBackfillCandidate candidate : candidates) {
				Long runExecutionId = parseLongSafe(candidate.launchedRunId());
				if (runExecutionId == null) {
					continue;
				}
				Long runRecordPk = jdbcTemplate.query(
						"select run_record_pk from controlplane_run_record where job_execution_id = ?",
						rs -> rs.next() ? rs.getObject(1, Long.class) : null,
						runExecutionId
				);
				if (runRecordPk == null) {
					continue;
				}
				jdbcTemplate.update(
						"update controlplane_trigger_event set launched_run_pk = ?, updated_at = ?, updated_by = ? where launched_run_pk is null and (trigger_event_pk = ? or trigger_event_id = ?)",
						runRecordPk,
						Timestamp.from(Instant.now()),
						auditActor,
						candidate.triggerEventPk(),
						candidate.triggerEventId()
				);
			}
		} catch (org.springframework.dao.DataAccessException ignored) {
			// Keep trigger persistence available even when run-record table state is optional.
		}
	}

	private Long parseLongSafe(String value) {
		String normalized = normalize(value);
		if (normalized.isBlank()) {
			return null;
		}
		try {
			return Long.parseLong(normalized);
		} catch (NumberFormatException ignored) {
			return null;
		}
	}

	private Long nextTriggerEventPk() {
		return nextPk("controlplane_trigger_event_pk");
	}

	private void ensurePkSequenceTable() {
		createTableIfMissing("controlplane_pk_sequence", """
				create table controlplane_pk_sequence (
					sequence_name varchar(120) not null primary key,
					next_value bigint not null,
					updated_at timestamp,
					created_by varchar(200),
					updated_by varchar(200)
				)
				""");
		ensureColumnExists("controlplane_pk_sequence", "updated_at", "timestamp");
		ensureColumnExists("controlplane_pk_sequence", "created_by", "varchar(200)");
		ensureColumnExists("controlplane_pk_sequence", "updated_by", "varchar(200)");
	}

	private long nextPk(String sequenceName) {
		String normalizedSequenceName = normalize(sequenceName).toLowerCase(Locale.ROOT);
		Timestamp now = Timestamp.from(Instant.now());
		for (int attempt = 0; attempt < 20; attempt++) {
			Long current = jdbcTemplate.query(
					"select next_value from controlplane_pk_sequence where sequence_name = ?",
					rs -> rs.next() ? rs.getLong(1) : null,
					normalizedSequenceName
			);
			if (current == null) {
				try {
					jdbcTemplate.update(
							"insert into controlplane_pk_sequence (sequence_name, next_value, updated_at, created_by, updated_by) values (?, ?, ?, ?, ?)",
							normalizedSequenceName,
							2L,
							now,
							auditActor,
							auditActor
					);
					return 1L;
				} catch (DuplicateKeyException ignored) {
					continue;
				}
			}
			int updated = jdbcTemplate.update(
					"update controlplane_pk_sequence set next_value = ?, updated_at = ?, updated_by = ? where sequence_name = ? and next_value = ?",
					current + 1,
					now,
					auditActor,
					normalizedSequenceName,
					current
			);
			if (updated == 1) {
				return current;
			}
		}
		throw new IllegalStateException("Unable to allocate primary key for sequence '" + normalizedSequenceName + "'.");
	}

	private Long resolveSchedulePk(String normalizedScheduleId) {
		if (normalizedScheduleId.isBlank()) {
			return null;
		}
		try {
			return jdbcTemplate.query(
					"select schedule_pk from controlplane_schedule where lower(trim(schedule_id)) = ?",
					rs -> rs.next() ? rs.getObject(1, Long.class) : null,
					normalizedScheduleId
			);
		} catch (org.springframework.dao.DataAccessException ignored) {
			// Keep trigger persistence available even when schedule table/column state is older or optional.
			return null;
		}
	}

	private String normalize(String value) {
		return value == null ? "" : value.trim();
	}

	private String blankToNull(String value) {
		String normalized = normalize(value);
		return normalized.isBlank() ? null : normalized;
	}

	private String resolveAuditActor(String applicationName) {
		String normalized = applicationName == null ? "" : applicationName.trim();
		return normalized.isBlank() ? "spring-etl-engine" : normalized;
	}

	private String normalizeScheduleId(String value) {
		return normalize(value).toLowerCase();
	}

	private boolean isSqlServerVendor(String vendor) {
		String normalized = normalize(vendor).toLowerCase(Locale.ROOT);
		return "mssql".equals(normalized) || "sqlserver".equals(normalized);
	}

	private String normalizeTriggerOrigin(String triggerOrigin,
	                                     String triggerSourceCode,
	                                     Long schedulePk,
	                                     String externalOriginKey) {
		String normalizedMasterCode = normalize(triggerSourceCode).toUpperCase(Locale.ROOT);
		if ("SCHEDULE".equals(normalizedMasterCode) || "EVENT".equals(normalizedMasterCode) || "MANUAL".equals(normalizedMasterCode)) {
			return normalizedMasterCode;
		}
		String normalizedOrigin = normalize(triggerOrigin).toUpperCase();
		if ("SCHEDULE".equals(normalizedOrigin) || "EVENT".equals(normalizedOrigin) || "MANUAL".equals(normalizedOrigin)) {
			return normalizedOrigin;
		}
		if (schedulePk != null) {
			return "SCHEDULE";
		}
		if (!normalize(externalOriginKey).isBlank()) {
			return "EVENT";
		}
		return "MANUAL";
	}

	private String normalizeTriggerSourceCode(String triggerOrigin,
	                                        Long schedulePk,
	                                        String externalOriginKey) {
		return normalizeTriggerOrigin(triggerOrigin, null, schedulePk, externalOriginKey);
	}

	private record TriggerSourceSeed(Long triggerSourcePk, String sourceCode, String displayName, String description) {
	}

	private record LaunchedRunPkBackfillCandidate(Long triggerEventPk, String triggerEventId, String launchedRunId) {
	}
}
