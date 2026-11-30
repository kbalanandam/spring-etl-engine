package com.etl.controlplane.jobs;

import com.etl.controlplane.triggers.InMemoryTriggerEventRegistry;
import com.etl.controlplane.triggers.TriggerEventRegistry;
import com.etl.controlplane.triggers.TriggerEventView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SelectedJobLaunchServiceTest {

	@TempDir
	Path tempDir;

	@Test
	void blocksManualLaunchAndRetainsBlockedDecisionInTriggerEvent() throws Exception {
		InMemoryTriggerEventRegistry triggerRegistry = new InMemoryTriggerEventRegistry(20);
		SelectedJobLaunchService service = service(triggerRegistry);
		when(bundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(
				new JobBundleSummaryView("customer-load", "Customer Load", createJobConfig(), "READY", List.of())));
		TriggerEventView active = triggerRegistry.recordAccepted("customer-load", "active", "operator", "accepted");
		assertTrue(triggerRegistry.tryAcquire("customer-load", active.triggerEventId(), "claim-running", Instant.EPOCH, true));
		TriggerEventView event = triggerRegistry.recordAccepted("customer-load", "manual_operator_request", "operator", "accepted");

		SelectedJobLaunchService.LaunchResult result = service.launchSelectedJob(
				"customer-load", "MANUAL", null, event.triggerEventId());

		assertFalse(result.started());
		assertEquals("ALREADY_RUNNING", result.decisionStatus());
		TriggerEventView recorded = triggerRegistry.listByJobKey("customer-load", 10).stream()
				.filter(item -> item.triggerEventId().equals(event.triggerEventId())).findFirst().orElseThrow();
		assertEquals("ALREADY_RUNNING", recorded.decisionStatus());
		assertEquals("BLOCKED", recorded.launchStatus());
	}

	@Test
	void blocksScheduledLaunchWithDistinctAuditDecision() throws Exception {
		InMemoryTriggerEventRegistry triggerRegistry = new InMemoryTriggerEventRegistry(20);
		SelectedJobLaunchService service = service(triggerRegistry);
		when(bundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(
				new JobBundleSummaryView("customer-load", "Customer Load", createJobConfig(), "READY", List.of())));
		TriggerEventView active = triggerRegistry.recordAccepted("customer-load", "active", "operator", "accepted");
		assertTrue(triggerRegistry.tryAcquire("customer-load", active.triggerEventId(), "claim-running", Instant.EPOCH, true));
		TriggerEventView event = triggerRegistry.recordAcceptedForSchedule(
				"sch-1", "customer-load", "schedule_tick", "scheduler", "accepted");

		SelectedJobLaunchService.LaunchResult result = service.launchScheduledOccurrence(
				"customer-load", "sch-1", event.triggerEventId());

		assertFalse(result.started());
		assertEquals("SKIPPED_OVERLAP", result.decisionStatus());
		TriggerEventView blocked = triggerRegistry.listByScheduleId("sch-1", 10).get(0);
		assertEquals("SKIPPED_OVERLAP", blocked.decisionStatus());
		assertEquals("BLOCKED", blocked.launchStatus());
	}

	@Test
	void blocksManualLaunchWhenScheduledLaunchOwnsTheSelectedJobClaim() throws Exception {
		InMemoryTriggerEventRegistry triggerRegistry = new InMemoryTriggerEventRegistry(20);
		SelectedJobLaunchService service = service(triggerRegistry);
		when(bundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(
				new JobBundleSummaryView("customer-load", "Customer Load", createJobConfig(), "READY", List.of())));
		TriggerEventView active = triggerRegistry.recordAcceptedForSchedule(
				"sch-1", "customer-load", "schedule_tick", "scheduler", "accepted");
		assertTrue(triggerRegistry.tryAcquire("customer-load", active.triggerEventId(), "claim-running", Instant.EPOCH, true));
		TriggerEventView event = triggerRegistry.recordAccepted("customer-load", "manual_operator_request", "operator", "accepted");

		SelectedJobLaunchService.LaunchResult result = service.launchSelectedJob(
				"customer-load", "MANUAL", null, event.triggerEventId());

		assertFalse(result.started());
		assertEquals("ALREADY_RUNNING", result.decisionStatus());
		TriggerEventView blocked = triggerRegistry.listByJobKey("customer-load", 10).stream()
				.filter(item -> item.triggerEventId().equals(event.triggerEventId())).findFirst().orElseThrow();
		assertEquals("BLOCKED", blocked.launchStatus());
	}

	@Test
	void explicitRecoveryMarksOriginalEventAbortedAndRecordsRecoveryEvent() {
		InMemoryTriggerEventRegistry triggerRegistry = new InMemoryTriggerEventRegistry(20);
		SelectedJobLaunchService service = service(triggerRegistry);
		TriggerEventView original = triggerRegistry.recordAccepted("customer-load", "manual", "operator", "accepted");
		assertTrue(triggerRegistry.tryAcquire("customer-load", original.triggerEventId(), "claim-stale", Instant.EPOCH, true));

		SelectedJobLaunchService.ActiveRunReleaseResult result = service.releaseActiveRun(
				"customer-load", "operator", "verified worker stopped", true);

		assertTrue(result.released());
		assertEquals("ACTIVE_RUN_RELEASED", result.decisionStatus());
		TriggerEventView recovered = triggerRegistry.listByJobKey("customer-load", 10).stream()
				.filter(event -> event.triggerEventId().equals(original.triggerEventId())).findFirst().orElseThrow();
		assertEquals("ABORTED", recovered.launchStatus());
		assertEquals("ACCEPTED", recovered.decisionStatus());
		assertTrue(triggerRegistry.listByJobKey("customer-load", 10).stream()
				.anyMatch(event -> "ACTIVE_RUN_RELEASED".equals(event.decisionStatus())));
	}

	private SelectedJobLaunchService service(InMemoryTriggerEventRegistry triggerRegistry) {
		return new SelectedJobLaunchService(
				bundleReadModelService,
				triggerRegistry,
				true,
				"SKIP_IF_RUNNING",
				"",
				"",
				"",
				"",
				"");
	}

	private final JobBundleReadModelService bundleReadModelService = mock(JobBundleReadModelService.class);

	private String createJobConfig() throws Exception {
		Path jobConfig = tempDir.resolve("job-config.yaml");
		Files.writeString(jobConfig, "name: customer-load\n");
		return jobConfig.toString();
	}
}
