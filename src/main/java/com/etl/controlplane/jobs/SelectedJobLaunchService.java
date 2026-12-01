package com.etl.controlplane.jobs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import com.etl.controlplane.triggers.TriggerEventRegistry;

/**
 * Launches selected-job ETL runs as a separate worker process.
 */
@Service
public class SelectedJobLaunchService {

	private static final Logger log = LoggerFactory.getLogger(SelectedJobLaunchService.class);

	private final JobBundleReadModelService jobBundleReadModelService;
	private final TriggerEventRegistry triggerEventRegistry;
	private final boolean launchEnabled;
	private final ActiveRunPolicy activeRunPolicy;
	private final String workerDatasourceUrl;
	private final String workerDatasourceUsername;
	private final String workerDatasourcePassword;
	private final String workerDatasourceDriverClassName;
	private final String workerConnectionInitSql;

	@Autowired
	public SelectedJobLaunchService(JobBundleReadModelService jobBundleReadModelService,
	                                TriggerEventRegistry triggerEventRegistry,
	                                @Value("${controlplane.job-launch.enabled:false}") boolean launchEnabled,
	                                @Value("${controlplane.job-launch.active-run-policy:SKIP_IF_RUNNING}") String activeRunPolicy,
	                                @Value("${controlplane.job-launch.worker.datasource.url:}") String workerDatasourceUrl,
	                                @Value("${controlplane.job-launch.worker.datasource.username:}") String workerDatasourceUsername,
	                                @Value("${controlplane.job-launch.worker.datasource.password:}") String workerDatasourcePassword,
	                                @Value("${controlplane.job-launch.worker.datasource.driver-class-name:}") String workerDatasourceDriverClassName,
	                                @Value("${controlplane.job-launch.worker.connection-init-sql:}") String workerConnectionInitSql) {
		this.jobBundleReadModelService = jobBundleReadModelService;
		this.triggerEventRegistry = triggerEventRegistry;
		this.launchEnabled = launchEnabled;
		this.activeRunPolicy = ActiveRunPolicy.from(activeRunPolicy);
		this.workerDatasourceUrl = normalize(workerDatasourceUrl);
		this.workerDatasourceUsername = normalize(workerDatasourceUsername);
		this.workerDatasourcePassword = normalize(workerDatasourcePassword);
		this.workerDatasourceDriverClassName = normalize(workerDatasourceDriverClassName);
		this.workerConnectionInitSql = normalize(workerConnectionInitSql);
	}

	public LaunchResult launchSelectedJob(String selectedJobKey, String triggerOrigin, String scheduleId) {
		return launchSelectedJob(selectedJobKey, triggerOrigin, scheduleId, null);
	}

	public LaunchResult launchSelectedJob(String selectedJobKey, String triggerOrigin, String scheduleId, String triggerEventId) {
		return launchSelectedJob(selectedJobKey, triggerOrigin, scheduleId, triggerEventId, false);
	}

	public LaunchResult launchScheduledOccurrence(String selectedJobKey, String scheduleId, String triggerEventId) {
		return launchSelectedJob(selectedJobKey, "SCHEDULE", scheduleId, triggerEventId, true);
	}

	private LaunchResult launchSelectedJob(String selectedJobKey,
	                                      String triggerOrigin,
	                                      String scheduleId,
	                                      String triggerEventId,
	                                      boolean scheduledOccurrence) {
		String normalizedJobKey = normalize(selectedJobKey).toLowerCase(Locale.ROOT);
		String claimId = "lg-" + UUID.randomUUID();
		if (normalizedJobKey.isBlank()) {
			return LaunchResult.skipped("Selected job key is blank.");
		}
		if (normalize(triggerEventId).isBlank()) {
			try {
				var event = "SCHEDULE".equalsIgnoreCase(normalize(triggerOrigin))
						? triggerEventRegistry.recordAcceptedForSchedule(scheduleId, normalizedJobKey, "launch_request", "controlplane",
								"Launch request received by the selected-job launcher.")
						: triggerEventRegistry.recordAccepted(normalizedJobKey, "launch_request", "controlplane",
								"Launch request received by the selected-job launcher.");
				triggerEventId = event.triggerEventId();
			} catch (RuntimeException ex) {
				log.error("CONTROLPLANE_LAUNCH event=launch_blocked reason=trigger_event_unavailable selectedJobKey={} message={}",
						normalizedJobKey, ex.getMessage(), ex);
				return LaunchResult.blocked("TRIGGER_EVENT_UNAVAILABLE", "Worker launch was blocked because its trigger event could not be recorded.");
			}
		}
		String normalizedTriggerEventId = normalize(triggerEventId);
		if (!launchEnabled) {
			String message = "Worker launch is disabled by controlplane.job-launch.enabled=false.";
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "LAUNCH_DISABLED", message);
			return LaunchResult.skipped(message);
		}

		var bundle = jobBundleReadModelService.findBundle(normalizedJobKey);
		if (bundle.isEmpty()) {
			String message = "Selected job bundle was not found.";
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "JOB_BUNDLE_NOT_FOUND", message);
			return LaunchResult.skipped(message);
		}

		Path jobConfigPath = Path.of(bundle.get().jobConfigPath()).normalize();
		if (!Files.isRegularFile(jobConfigPath)) {
			String message = "Selected job-config.yaml is missing at " + jobConfigPath + ".";
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "JOB_CONFIG_MISSING", message);
			return LaunchResult.skipped(message);
		}

		String javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		String classPath = normalize(System.getProperty("java.class.path"));
		if (classPath.isBlank()) {
			String message = "Classpath is unavailable for worker process launch.";
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "WORKER_CLASSPATH_UNAVAILABLE", message);
			return LaunchResult.skipped(message);
		}

		boolean claimAcquired = false;
		boolean enforceActiveRun = activeRunPolicy == ActiveRunPolicy.SKIP_IF_RUNNING;
		try {
			claimAcquired = triggerEventRegistry.tryAcquire(
					normalizedJobKey,
					normalizedTriggerEventId,
					claimId,
					Instant.now(),
					enforceActiveRun);
		} catch (DataAccessException ex) {
			String message = "Worker launch was blocked because its trigger-event ledger could not be updated: " + ex.getMessage();
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "LAUNCH_GUARD_UNAVAILABLE", message);
			log.error("CONTROLPLANE_LAUNCH event=launch_blocked reason=trigger_event_ledger_unavailable selectedJobKey={} triggerEventId={} message={}",
					normalizedJobKey, normalizedTriggerEventId, ex.getMessage(), ex);
			return LaunchResult.blocked("LAUNCH_GUARD_UNAVAILABLE", message);
		}
		if (!claimAcquired && enforceActiveRun) {
			Optional<TriggerEventRegistry.ActiveLaunch> activeLaunch;
			try {
				activeLaunch = triggerEventRegistry.findActive(normalizedJobKey);
			} catch (DataAccessException ex) {
				String message = "Worker launch was blocked because the active-run guard could not be read: " + ex.getMessage();
				recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "LAUNCH_GUARD_UNAVAILABLE", message);
				log.error("CONTROLPLANE_LAUNCH event=launch_blocked reason=guard_read_failed selectedJobKey={} triggerEventId={} message={}",
						normalizedJobKey, normalizedTriggerEventId, ex.getMessage(), ex);
				return LaunchResult.blocked("LAUNCH_GUARD_UNAVAILABLE", message);
			}
			String decisionStatus = scheduledOccurrence
					? "SKIPPED_OVERLAP"
					: "ALREADY_RUNNING";
			String message = describeActiveLaunch(normalizedJobKey, activeLaunch);
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, decisionStatus, message);
			log.info("CONTROLPLANE_LAUNCH event=launch_blocked reason=active_selected_job_run decisionStatus={} selectedJobKey={} triggerEventId={} activeClaimId={}",
					decisionStatus,
					normalizedJobKey,
					normalizedTriggerEventId,
					activeLaunch.map(TriggerEventRegistry.ActiveLaunch::claimId).orElse("unknown"));
			return LaunchResult.blocked(decisionStatus, message);
		}
		if (!claimAcquired) {
			String message = "Worker launch attempt could not be recorded in the launch ledger.";
			log.error("CONTROLPLANE_LAUNCH event=launch_blocked reason=attempt_claim_not_recorded selectedJobKey={} claimId={}",
					normalizedJobKey, claimId);
			recordLaunchBlocked(normalizedJobKey, normalizedTriggerEventId, "LAUNCH_GUARD_UNAVAILABLE", message);
			return LaunchResult.blocked("LAUNCH_GUARD_UNAVAILABLE", message);
		}

		java.util.List<String> command = new java.util.ArrayList<>();
		command.add(javaExecutable);
		command.add("-Detl.config.job=" + jobConfigPath);
		command.add("-Detl.config.allow-demo-fallback=false");
		if (!workerDatasourceUrl.isBlank()) {
			command.add("-Dspring.datasource.url=" + workerDatasourceUrl);
		}
		if (!workerDatasourceUsername.isBlank()) {
			command.add("-Dspring.datasource.username=" + workerDatasourceUsername);
		}
		if (!workerDatasourcePassword.isBlank()) {
			command.add("-Dspring.datasource.password=" + workerDatasourcePassword);
		}
		if (!workerDatasourceDriverClassName.isBlank()) {
			command.add("-Dspring.datasource.driver-class-name=" + workerDatasourceDriverClassName);
		}
		if (!workerConnectionInitSql.isBlank()) {
			command.add("-Dspring.datasource.hikari.connection-init-sql=" + workerConnectionInitSql);
		}
		if (!normalizedTriggerEventId.isBlank()) {
			command.add("-Dcontrolplane.trigger-event-id=" + normalizedTriggerEventId);
		}
		command.add("-cp");
		command.add(classPath);
		command.add("com.etl.ETLEngineApplication");

		ProcessBuilder processBuilder = new ProcessBuilder(command);
		processBuilder.redirectErrorStream(true);
		processBuilder.inheritIO();

		String normalizedOrigin = normalize(triggerOrigin).toUpperCase();
		String normalizedScheduleId = normalize(scheduleId);
		String claimIdForCompletion = claimAcquired ? claimId : null;
		try {
			Process process = processBuilder.start();
			long pid = process.pid();
			if (claimAcquired) {
				try {
					if (!triggerEventRegistry.updateWorkerPid(normalizedTriggerEventId, claimId, pid)) {
						log.error("CONTROLPLANE_LAUNCH event=active_run_pid_update_failed selectedJobKey={} claimId={} pid={} reason=claim_not_found",
								normalizedJobKey, claimId, pid);
					}
				} catch (DataAccessException ex) {
					log.error("CONTROLPLANE_LAUNCH event=active_run_pid_update_failed selectedJobKey={} claimId={} pid={} message={}",
							normalizedJobKey, claimId, pid, ex.getMessage(), ex);
				}
			}
			log.info("CONTROLPLANE_LAUNCH event=launch_started triggerOrigin={} scheduleId={} triggerEventId={} selectedJobKey={} pid={} jobConfigPath={}",
					normalizedOrigin,
					normalizedScheduleId,
					normalizedTriggerEventId,
					normalizedJobKey,
					pid,
					jobConfigPath);
			Thread completionWatcher = new Thread(
					() -> waitForLaunchCompletion(process, normalizedJobKey, normalizedOrigin, normalizedScheduleId,
							normalizedTriggerEventId, claimIdForCompletion),
					"controlplane-launch-wait-" + normalizedJobKey.replaceAll("[^a-zA-Z0-9_-]", "-"));
			completionWatcher.setDaemon(true);
			completionWatcher.start();
			return LaunchResult.started(pid, jobConfigPath.toString());
		} catch (IOException ex) {
			String failureMessage = "Worker process start failed: " + ex.getMessage();
			if (claimAcquired) {
				finishAttempt(normalizedTriggerEventId, claimId, TriggerEventRegistry.LaunchStatus.FAILED, null, failureMessage, null);
			}
			log.error("CONTROLPLANE_LAUNCH event=launch_failed triggerOrigin={} scheduleId={} triggerEventId={} selectedJobKey={} reason=process_start_failed message={}",
					normalizedOrigin,
					normalizedScheduleId,
					normalizedTriggerEventId,
					normalizedJobKey,
					ex.getMessage(),
					ex);
			return LaunchResult.failed("Worker process start failed: " + ex.getMessage());
		}
	}

	public ActiveRunReleaseResult releaseActiveRun(String selectedJobKey, String requestedBy, String reason, boolean workerStopped) {
		String normalizedJobKey = normalize(selectedJobKey).toLowerCase(Locale.ROOT);
		String normalizedRequestedBy = normalize(requestedBy);
		String normalizedReason = normalize(reason);
		if (!workerStopped || normalizedJobKey.isBlank() || normalizedRequestedBy.isBlank() || normalizedReason.isBlank()) {
			throw new IllegalArgumentException("selectedJobKey, requestedBy, reason, and workerStopped confirmation are required.");
		}

		Optional<TriggerEventRegistry.ActiveLaunch> activeLaunch = triggerEventRegistry.findActive(normalizedJobKey);
		if (activeLaunch.isEmpty()) {
			return new ActiveRunReleaseResult(false, "NO_ACTIVE_RUN", "No active or unresolved launch claim exists for this selected job.", null);
		}

		TriggerEventRegistry.ActiveLaunch claim = activeLaunch.get();
		String message = "Operator '" + normalizedRequestedBy + "' confirmed the worker stopped and requested that the attempt be marked ABORTED. "
				+ "Reason='" + normalizedReason + "' claimId='" + claim.claimId() + "' claimedAt='" + claim.claimedAt()
				+ "' workerPid='" + claim.workerPid() + "'.";
		var auditEvent = triggerEventRegistry.recordAccepted(
				normalizedJobKey,
				"active_run_recovery",
				normalizedRequestedBy,
				message);

		try {
			if (!finishAttempt(claim.triggerEventId(),
					claim.claimId(),
					TriggerEventRegistry.LaunchStatus.ABORTED,
					null,
					message,
					normalizedRequestedBy)) {
				String conflictMessage = message + " The claim changed before recovery; no claim was updated.";
				updateTriggerDecision(auditEvent.triggerEventId(), "ACTIVE_RUN_RELEASE_FAILED", conflictMessage);
				return new ActiveRunReleaseResult(false, "ACTIVE_RUN_RELEASE_FAILED", conflictMessage, auditEvent.triggerEventId());
			}
		} catch (RuntimeException ex) {
			String failureMessage = message + " Claim recovery update failed: " + ex.getMessage();
			updateTriggerDecision(auditEvent.triggerEventId(), "ACTIVE_RUN_RELEASE_FAILED", failureMessage);
			throw ex;
		}

		String releasedMessage = message + " The unresolved claim was retained with ABORTED status.";
		updateTriggerDecision(auditEvent.triggerEventId(), "ACTIVE_RUN_RELEASED", releasedMessage);
		log.warn("CONTROLPLANE_LAUNCH event=active_run_attempt_aborted selectedJobKey={} claimId={} requestedBy={} reason={}",
				normalizedJobKey, claim.claimId(), normalizedRequestedBy, normalizedReason);
		return new ActiveRunReleaseResult(true, "ACTIVE_RUN_RELEASED", releasedMessage, auditEvent.triggerEventId());
	}

	private void waitForLaunchCompletion(Process process,
	                                     String selectedJobKey,
	                                     String triggerOrigin,
	                                     String scheduleId,
	                                     String triggerEventId,
	                                     String claimId) {
		try {
			int exitCode = process.waitFor();
			log.info("CONTROLPLANE_LAUNCH event=launch_finished triggerOrigin={} scheduleId={} selectedJobKey={} pid={} exitCode={}",
					triggerOrigin,
					scheduleId,
					selectedJobKey,
					process.pid(),
					exitCode);
			if (claimId != null) {
				TriggerEventRegistry.LaunchStatus status = exitCode == 0
						? TriggerEventRegistry.LaunchStatus.SUCCEEDED
						: TriggerEventRegistry.LaunchStatus.FAILED;
				String outcome = exitCode == 0
						? "Worker process completed successfully."
						: "Worker process exited with non-zero code " + exitCode + ".";
				finishAttempt(triggerEventId, claimId, status, exitCode, outcome, null);
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			log.warn("CONTROLPLANE_LAUNCH event=launch_wait_interrupted triggerOrigin={} scheduleId={} selectedJobKey={} pid={}",
					triggerOrigin,
					scheduleId,
					selectedJobKey,
					process.pid());
		}
	}

	private void recordLaunchBlocked(String selectedJobKey, String triggerEventId, String decisionStatus, String message) {
		if (normalize(selectedJobKey).isBlank() || normalize(triggerEventId).isBlank()) {
			return;
		}
		try {
			if (!triggerEventRegistry.recordLaunchBlocked(selectedJobKey, triggerEventId, decisionStatus, Instant.now(), message)) {
				log.error("CONTROLPLANE_LAUNCH event=attempt_audit_failed selectedJobKey={} triggerEventId={} reason=blocked_attempt_not_recorded",
						selectedJobKey, triggerEventId);
			}
		} catch (RuntimeException ex) {
			log.error("CONTROLPLANE_LAUNCH event=attempt_audit_failed selectedJobKey={} triggerEventId={} message={}",
					selectedJobKey, triggerEventId, ex.getMessage(), ex);
		}
	}

	private boolean finishAttempt(String triggerEventId,
	                              String claimId,
	                              TriggerEventRegistry.LaunchStatus status,
	                              Integer workerExitCode,
	                              String message,
	                              String updatedBy) {
		try {
			boolean finished = triggerEventRegistry.finishLaunch(triggerEventId, claimId, status, workerExitCode, message, updatedBy);
			if (!finished) {
				log.error("CONTROLPLANE_LAUNCH event=attempt_finish_failed triggerEventId={} claimId={} status={} reason=attempt_not_found_or_not_in_progress",
						triggerEventId, claimId, status);
			}
			return finished;
		} catch (RuntimeException ex) {
			log.error("CONTROLPLANE_LAUNCH event=attempt_finish_failed triggerEventId={} claimId={} status={} message={}",
					triggerEventId, claimId, status, ex.getMessage(), ex);
			throw ex;
		}
	}

	private void updateTriggerDecision(String triggerEventId, String decisionStatus, String message) {
		String normalizedTriggerEventId = normalize(triggerEventId);
		if (normalizedTriggerEventId.isBlank()) {
			return;
		}
		try {
			if (!triggerEventRegistry.updateDecision(normalizedTriggerEventId, decisionStatus, message)) {
				log.error("CONTROLPLANE_LAUNCH event=trigger_decision_update_failed triggerEventId={} decisionStatus={} reason=event_not_found",
						normalizedTriggerEventId, decisionStatus);
			}
		} catch (RuntimeException ex) {
			log.error("CONTROLPLANE_LAUNCH event=trigger_decision_update_failed triggerEventId={} decisionStatus={} message={}",
					normalizedTriggerEventId, decisionStatus, ex.getMessage(), ex);
		}
	}

	private String describeActiveLaunch(String selectedJobKey,
	                                    Optional<TriggerEventRegistry.ActiveLaunch> activeLaunch) {
		if (activeLaunch.isEmpty()) {
			return "Worker launch was blocked because selected job '" + selectedJobKey
					+ "' already has an active or unresolved launch claim.";
		}
		TriggerEventRegistry.ActiveLaunch claim = activeLaunch.get();
		return "Worker launch was blocked because selected job '" + selectedJobKey
				+ "' has an active or unresolved launch claim [claimId=" + claim.claimId()
				+ ", triggerEventId=" + claim.triggerEventId()
				+ ", claimedAt=" + claim.claimedAt()
				+ ", workerPid=" + claim.workerPid() + "].";
	}

	private String normalize(String value) {
		return value == null ? "" : value.trim();
	}

	public enum ActiveRunPolicy {
		SKIP_IF_RUNNING,
		ALLOW;

		static ActiveRunPolicy from(String raw) {
			String normalized = raw == null ? "" : raw.trim();
			return normalized.isBlank() ? SKIP_IF_RUNNING : valueOf(normalized.toUpperCase(Locale.ROOT));
		}
	}

	public record ActiveRunReleaseResult(boolean released, String decisionStatus, String message, String triggerEventId) {
	}

	public record LaunchResult(boolean started, String message, String decisionStatus) {
		public LaunchResult(boolean started, String message) {
			this(started, message, started ? "ACCEPTED" : "LAUNCH_SKIPPED");
		}

		static LaunchResult started(long pid, String jobConfigPath) {
			return new LaunchResult(true, "Worker launch started [pid=" + pid + "] jobConfigPath='" + jobConfigPath + "'.", "ACCEPTED");
		}

		static LaunchResult skipped(String message) {
			return new LaunchResult(false, message == null ? "Worker launch skipped." : message.trim(), "LAUNCH_SKIPPED");
		}

		static LaunchResult blocked(String decisionStatus, String message) {
			return new LaunchResult(false, message == null ? "Worker launch blocked." : message.trim(), decisionStatus);
		}

		static LaunchResult failed(String message) {
			return new LaunchResult(false, message == null ? "Worker launch failed." : message.trim(), "LAUNCH_FAILED");
		}
	}
}
