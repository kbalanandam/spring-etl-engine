package com.etl.controlplane.triggers;

import java.util.List;
import java.time.Instant;
import java.util.Optional;

public interface TriggerEventRegistry {

	enum LaunchStatus {
		NOT_STARTED,
		IN_PROGRESS,
		SUCCEEDED,
		BLOCKED,
		FAILED,
		ABORTED
	}

	record ActiveLaunch(String selectedJobKey, String claimId, String triggerEventId, Instant claimedAt, Long workerPid) {
	}

	TriggerEventView recordAccepted(String jobKey, String reason, String requestedBy, String message);

	TriggerEventView recordAcceptedForSchedule(String scheduleId, String jobKey, String reason, String requestedBy, String message);

	default TriggerEventView recordDuplicateSuppressed(String scheduleId, String jobKey, String reason, String requestedBy,
	                                                    String message, String duplicateOfTriggerEventId) {
		TriggerEventView event = scheduleId == null
				? recordAccepted(jobKey, reason, requestedBy, message)
				: recordAcceptedForSchedule(scheduleId, jobKey, reason, requestedBy, message);
		updateDecision(event.triggerEventId(), "DUPLICATE_SUPPRESSED", message);
		return event;
	}

	default boolean updateDecision(String triggerEventId, String decisionStatus, String message) {
		return false;
	}

	default boolean tryAcquire(String selectedJobKey, String triggerEventId, String claimId, Instant claimedAt, boolean enforceActiveRun) {
		return false;
	}

	default boolean recordLaunchBlocked(String selectedJobKey, String triggerEventId, String decisionStatus, Instant attemptedAt, String message) {
		return false;
	}

	default Optional<ActiveLaunch> findActive(String selectedJobKey) {
		return Optional.empty();
	}

	default boolean updateWorkerPid(String triggerEventId, String claimId, long workerPid) {
		return false;
	}

	default boolean finishLaunch(String triggerEventId, String claimId, LaunchStatus status, Integer workerExitCode,
	                             String message, String updatedBy) {
		return false;
	}

	List<TriggerEventView> listByJobKey(String jobKey, int limit);

	default List<TriggerEventView> listByJobKey(String jobKey, int offset, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		int safeOffset = Math.max(0, offset);
		int fetchSize = safeOffset + limit;
		List<TriggerEventView> events = listByJobKey(jobKey, fetchSize);
		if (safeOffset >= events.size()) {
			return List.of();
		}
		int toIndex = Math.min(events.size(), safeOffset + limit);
		return events.subList(safeOffset, toIndex);
	}

	default long countByJobKey(String jobKey) {
		return listByJobKey(jobKey, Integer.MAX_VALUE).size();
	}

	List<TriggerEventView> listByScheduleId(String scheduleId, int limit);

	default List<TriggerEventView> listByScheduleId(String scheduleId, int offset, int limit) {
		if (limit <= 0) {
			return List.of();
		}
		int safeOffset = Math.max(0, offset);
		int fetchSize = safeOffset + limit;
		List<TriggerEventView> events = listByScheduleId(scheduleId, fetchSize);
		if (safeOffset >= events.size()) {
			return List.of();
		}
		int toIndex = Math.min(events.size(), safeOffset + limit);
		return events.subList(safeOffset, toIndex);
	}

	default long countByScheduleId(String scheduleId) {
		return listByScheduleId(scheduleId, Integer.MAX_VALUE).size();
	}
}
