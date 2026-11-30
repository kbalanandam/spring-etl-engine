package com.etl.controlplane.triggers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory trigger-event registry for early UI/control-plane work.
 */
@Component
@ConditionalOnProperty(name = "controlplane.triggers.persistence.mode", havingValue = "memory", matchIfMissing = true)
public class InMemoryTriggerEventRegistry implements TriggerEventRegistry {

	private final Map<String, Deque<TriggerEventView>> eventsByJobKey = new ConcurrentHashMap<>();
	private final Map<String, Deque<TriggerEventView>> eventsByScheduleId = new ConcurrentHashMap<>();

	@Autowired
	public InMemoryTriggerEventRegistry() {
	}

	public InMemoryTriggerEventRegistry(int ignoredRetention) {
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
	public boolean updateDecision(String triggerEventId, String decisionStatus, String message) {
		String normalizedId = normalize(triggerEventId);
		if (normalizedId.isBlank()) {
			return false;
		}
		TriggerEventView current = findEvent(normalizedId);
		if (current == null) {
			return false;
		}
		TriggerEventView updated = new TriggerEventView(
				current.triggerEventId(),
				current.jobKey(),
				decisionStatus == null ? "" : decisionStatus.trim().toUpperCase(java.util.Locale.ROOT),
				current.reason(),
				current.requestedBy(),
				current.requestedAt(),
				current.launchedRunId(),
				message,
				current.triggerOrigin(),
				current.launchStatus(),
				current.workerPid(),
				current.workerExitCode(),
				current.launchMessage(),
				current.duplicateOfTriggerEventId(),
				current.claimId(),
				current.activeRunGuardEnabled()
		);
		replaceEvent(eventsByJobKey.get(current.jobKey()), normalizedId, updated);
		String scheduleId = findScheduleId(normalizedId);
		if (!scheduleId.isBlank()) {
			replaceEvent(eventsByScheduleId.get(scheduleId), normalizedId, updated);
		}
		return true;
	}

	@Override
	public TriggerEventView recordDuplicateSuppressed(String scheduleId, String jobKey, String reason, String requestedBy,
	                                                  String message, String duplicateOfTriggerEventId) {
		return recordEvent(scheduleId, scheduleId == null ? "MANUAL" : "SCHEDULE", jobKey, reason, requestedBy,
				message, "DUPLICATE_SUPPRESSED", duplicateOfTriggerEventId);
	}

	@Override
	public boolean tryAcquire(String selectedJobKey, String triggerEventId, String claimId, Instant claimedAt, boolean enforceActiveRun) {
		String key = normalizeJobKey(selectedJobKey);
		Deque<TriggerEventView> queue = eventsByJobKey.get(key);
		if (queue == null || normalize(triggerEventId).isBlank() || normalize(claimId).isBlank() || claimedAt == null) {
			return false;
		}
		synchronized (queue) {
			TriggerEventView current = findEventInQueue(queue, triggerEventId);
			if (current == null || !"NOT_STARTED".equals(current.launchStatus())) {
				return false;
			}
			if (enforceActiveRun && queue.stream().anyMatch(event ->
					"IN_PROGRESS".equals(event.launchStatus()) && Boolean.TRUE.equals(event.activeRunGuardEnabled()))) {
				return false;
			}
			TriggerEventView updated = copy(current, current.decisionStatus(), "IN_PROGRESS", normalize(claimId),
					null, null, enforceActiveRun, null, current.duplicateOfTriggerEventId());
			replaceEvent(queue, triggerEventId, updated);
			return true;
		}
	}

	@Override
	public boolean recordLaunchBlocked(String selectedJobKey, String triggerEventId, String decisionStatus,
	                                  Instant attemptedAt, String message) {
		Deque<TriggerEventView> queue = eventsByJobKey.get(normalizeJobKey(selectedJobKey));
		if (queue == null || attemptedAt == null) {
			return false;
		}
		synchronized (queue) {
			TriggerEventView current = findEventInQueue(queue, triggerEventId);
			if (current == null || (!"NOT_STARTED".equals(current.launchStatus()) && !"IN_PROGRESS".equals(current.launchStatus()))) {
				return false;
			}
			replaceEvent(queue, triggerEventId, copy(current, decisionStatus, "BLOCKED", current.claimId(),
					null, null, false, message, current.duplicateOfTriggerEventId()));
			String scheduleId = findScheduleId(triggerEventId);
			if (!scheduleId.isBlank()) {
				replaceEvent(eventsByScheduleId.get(scheduleId), triggerEventId,
						copy(current, decisionStatus, "BLOCKED", current.claimId(), null, null, false,
								message, current.duplicateOfTriggerEventId()));
			}
			return true;
		}
	}

	@Override
	public Optional<ActiveLaunch> findActive(String selectedJobKey) {
		Deque<TriggerEventView> queue = eventsByJobKey.get(normalizeJobKey(selectedJobKey));
		if (queue == null) {
			return Optional.empty();
		}
		synchronized (queue) {
			return queue.stream()
					.filter(event -> "IN_PROGRESS".equals(event.launchStatus()) && Boolean.TRUE.equals(event.activeRunGuardEnabled()))
					.findFirst()
					.map(event -> new ActiveLaunch(event.jobKey(), event.claimId(), event.triggerEventId(), event.requestedAt(), event.workerPid()));
		}
	}

	@Override
	public boolean updateWorkerPid(String triggerEventId, String claimId, long workerPid) {
		return updateLaunch(triggerEventId, claimId, current -> copy(current, current.decisionStatus(), current.launchStatus(),
				current.claimId(), workerPid, current.workerExitCode(), current.activeRunGuardEnabled(),
				current.launchMessage(), current.duplicateOfTriggerEventId()));
	}

	@Override
	public boolean finishLaunch(String triggerEventId, String claimId, LaunchStatus status, Integer workerExitCode,
	                           String message, String updatedBy) {
		if (status != LaunchStatus.SUCCEEDED && status != LaunchStatus.FAILED && status != LaunchStatus.ABORTED) {
			return false;
		}
		return updateLaunch(triggerEventId, claimId, current -> copy(current, current.decisionStatus(), status.name(),
				current.claimId(), current.workerPid(), workerExitCode, false, message,
				current.duplicateOfTriggerEventId()));
	}

	private TriggerEventView recordAcceptedInternal(String scheduleId,
	                                              String triggerOrigin,
	                                              String jobKey,
	                                              String reason,
	                                              String requestedBy,
	                                              String message) {
		return recordEvent(scheduleId, triggerOrigin, jobKey, reason, requestedBy, message, "ACCEPTED", null);
	}

	private TriggerEventView recordEvent(String scheduleId, String triggerOrigin, String jobKey, String reason,
	                                    String requestedBy, String message, String decisionStatus,
	                                    String duplicateOfTriggerEventId) {
		String normalizedJobKey = normalizeJobKey(jobKey);
		String normalizedScheduleId = normalize(scheduleId);
		TriggerEventView event = new TriggerEventView(
				"te-" + UUID.randomUUID(),
				normalizedJobKey,
				decisionStatus,
				normalize(reason),
				normalize(requestedBy),
				Instant.now(),
				null,
				message,
				normalize(triggerOrigin),
				"NOT_STARTED",
				null,
				null,
				null,
				normalize(duplicateOfTriggerEventId).isBlank() ? null : normalize(duplicateOfTriggerEventId),
				null,
				false
		);
		Deque<TriggerEventView> queue = eventsByJobKey.computeIfAbsent(normalizedJobKey, ignored -> new ArrayDeque<>());
		synchronized (queue) {
			queue.addFirst(event);
		}
		if (!normalizedScheduleId.isBlank()) {
			Deque<TriggerEventView> scheduleQueue = eventsByScheduleId.computeIfAbsent(normalizedScheduleId, ignored -> new ArrayDeque<>());
			synchronized (scheduleQueue) {
				scheduleQueue.addFirst(event);
			}
		}
		return event;
	}

	@Override
	public List<TriggerEventView> listByJobKey(String jobKey, int limit) {
		return listFromQueue(eventsByJobKey.get(normalizeJobKey(jobKey)), limit);
	}

	@Override
	public List<TriggerEventView> listByJobKey(String jobKey, int offset, int limit) {
		return listFromQueue(eventsByJobKey.get(normalizeJobKey(jobKey)), offset, limit);
	}

	@Override
	public long countByJobKey(String jobKey) {
		return countQueue(eventsByJobKey.get(normalizeJobKey(jobKey)));
	}

	@Override
	public List<TriggerEventView> listByScheduleId(String scheduleId, int limit) {
		return listFromQueue(eventsByScheduleId.get(normalize(scheduleId)), limit);
	}

	@Override
	public List<TriggerEventView> listByScheduleId(String scheduleId, int offset, int limit) {
		return listFromQueue(eventsByScheduleId.get(normalize(scheduleId)), offset, limit);
	}

	@Override
	public long countByScheduleId(String scheduleId) {
		return countQueue(eventsByScheduleId.get(normalize(scheduleId)));
	}

	private List<TriggerEventView> listFromQueue(Deque<TriggerEventView> queue, int limit) {
		return listFromQueue(queue, 0, limit);
	}

	private List<TriggerEventView> listFromQueue(Deque<TriggerEventView> queue, int offset, int limit) {
		if (queue == null || limit <= 0) {
			return List.of();
		}
		int safeOffset = Math.max(0, offset);
		synchronized (queue) {
			return queue.stream()
					.skip(safeOffset)
					.limit(limit)
					.toList();
		}
	}

	private long countQueue(Deque<TriggerEventView> queue) {
		if (queue == null) {
			return 0L;
		}
		synchronized (queue) {
			return queue.size();
		}
	}

	private void replaceEvent(Deque<TriggerEventView> queue, String triggerEventId, TriggerEventView updated) {
		if (queue == null) {
			return;
		}
		synchronized (queue) {
			List<TriggerEventView> events = queue.stream()
					.map(event -> triggerEventId.equals(event.triggerEventId()) ? updated : event)
					.toList();
			queue.clear();
			queue.addAll(events);
		}
	}

	private boolean updateLaunch(String triggerEventId, String claimId, java.util.function.Function<TriggerEventView, TriggerEventView> update) {
		String normalizedId = normalize(triggerEventId);
		TriggerEventView current = findEvent(normalizedId);
		if (current == null || !"IN_PROGRESS".equals(current.launchStatus())
				|| !normalize(claimId).equals(normalize(current.claimId()))) {
			return false;
		}
		Deque<TriggerEventView> queue = eventsByJobKey.get(normalizeJobKey(current.jobKey()));
		if (queue == null) {
			return false;
		}
		synchronized (queue) {
			TriggerEventView latest = findEventInQueue(queue, normalizedId);
			if (latest == null || !"IN_PROGRESS".equals(latest.launchStatus())
					|| !normalize(claimId).equals(normalize(latest.claimId()))) {
				return false;
			}
			TriggerEventView updated = update.apply(latest);
			replaceEvent(queue, normalizedId, updated);
			String scheduleId = findScheduleId(normalizedId);
			if (!scheduleId.isBlank()) {
				replaceEvent(eventsByScheduleId.get(scheduleId), normalizedId, updated);
			}
			return true;
		}
	}

	private TriggerEventView copy(TriggerEventView current, String decisionStatus, String launchStatus, String claimId,
	                             Long workerPid, Integer workerExitCode, Boolean activeRunGuardEnabled,
	                             String launchMessage, String duplicateOfTriggerEventId) {
		return new TriggerEventView(current.triggerEventId(), current.jobKey(), decisionStatus,
				current.reason(), current.requestedBy(), current.requestedAt(), current.launchedRunId(), current.message(),
				current.triggerOrigin(), launchStatus, workerPid, workerExitCode, launchMessage,
				duplicateOfTriggerEventId, claimId, activeRunGuardEnabled);
	}

	private TriggerEventView findEventInQueue(Deque<TriggerEventView> queue, String triggerEventId) {
		String normalizedId = normalize(triggerEventId);
		return queue.stream().filter(event -> normalizedId.equals(event.triggerEventId())).findFirst().orElse(null);
	}

	private String findScheduleId(String triggerEventId) {
		for (Map.Entry<String, Deque<TriggerEventView>> entry : eventsByScheduleId.entrySet()) {
			Deque<TriggerEventView> queue = entry.getValue();
			synchronized (queue) {
				if (queue.stream().anyMatch(event -> triggerEventId.equals(event.triggerEventId()))) {
					return entry.getKey();
				}
			}
		}
		return "";
	}

	private TriggerEventView findEvent(String triggerEventId) {
		for (Deque<TriggerEventView> queue : eventsByJobKey.values()) {
			synchronized (queue) {
				for (TriggerEventView event : queue) {
					if (triggerEventId.equals(event.triggerEventId())) {
						return event;
					}
				}
			}
		}
		return null;
	}

	private String normalizeJobKey(String value) {
		return normalize(value).toLowerCase(Locale.ROOT);
	}

	private String normalize(String value) {
		return value == null ? "" : value.trim();
	}
}
