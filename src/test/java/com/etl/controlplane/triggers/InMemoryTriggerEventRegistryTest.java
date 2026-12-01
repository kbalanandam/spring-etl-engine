package com.etl.controlplane.triggers;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryTriggerEventRegistryTest {

	@Test
	void recordsAndListsEventsInReverseChronologicalOrder() throws Exception {
		InMemoryTriggerEventRegistry registry = new InMemoryTriggerEventRegistry(10);
		TriggerEventView first = registry.recordAccepted("customer-load", "reason-a", "user-a", "first");
		Thread.sleep(5L);
		TriggerEventView second = registry.recordAccepted("customer-load", "reason-b", "user-b", "second");

		List<TriggerEventView> events = registry.listByJobKey("customer-load", 10);

		assertEquals(2, events.size());
		assertEquals(second.triggerEventId(), events.get(0).triggerEventId());
		assertEquals(first.triggerEventId(), events.get(1).triggerEventId());
		assertNotNull(events.get(0).requestedAt());
	}

	@Test
	void retainsAllEventsBeyondConfiguredLegacyRetentionLimit() {
		InMemoryTriggerEventRegistry registry = new InMemoryTriggerEventRegistry(2);
		registry.recordAccepted("customer-load", "reason-a", "user-a", "first");
		registry.recordAccepted("customer-load", "reason-b", "user-b", "second");
		registry.recordAccepted("customer-load", "reason-c", "user-c", "third");

		List<TriggerEventView> events = registry.listByJobKey("customer-load", 10);
		assertEquals(3, events.size());
		assertEquals("reason-c", events.get(0).reason());
		assertEquals("reason-b", events.get(1).reason());
		assertEquals("reason-a", events.get(2).reason());
	}

	@Test
	void recordsAndListsEventsByScheduleId() {
		InMemoryTriggerEventRegistry registry = new InMemoryTriggerEventRegistry(10);
		registry.recordAcceptedForSchedule("sch-1", "customer-load", "schedule_tick", "scheduler", "first");
		registry.recordAcceptedForSchedule("sch-2", "customer-load", "schedule_tick", "scheduler", "other");
		registry.recordAcceptedForSchedule("sch-1", "customer-load", "schedule_tick", "scheduler", "second");

		List<TriggerEventView> events = registry.listByScheduleId("sch-1", 10);

		assertEquals(2, events.size());
		assertEquals("second", events.get(0).message());
		assertEquals("first", events.get(1).message());
	}

	@Test
	void updatesDecisionInJobAndScheduleHistory() {
		InMemoryTriggerEventRegistry registry = new InMemoryTriggerEventRegistry(10);
		TriggerEventView event = registry.recordAcceptedForSchedule("sch-1", "customer-load", "schedule_tick", "scheduler", "accepted");

		assertTrue(registry.updateDecision(event.triggerEventId(), "SKIPPED_OVERLAP", "active run"));

		assertEquals("SKIPPED_OVERLAP", registry.listByJobKey("customer-load", 10).get(0).decisionStatus());
		assertEquals("active run", registry.listByScheduleId("sch-1", 10).get(0).message());
	}

	@Test
	void retainsDuplicateSuppressionAsVisibleEventLinkedToOriginal() {
		InMemoryTriggerEventRegistry registry = new InMemoryTriggerEventRegistry(1);
		TriggerEventView original = registry.recordAcceptedForSchedule("sch-1", "customer-load", "manual", "operator", "accepted");

		TriggerEventView duplicate = registry.recordDuplicateSuppressed(
				"sch-1", "customer-load", "manual", "operator", "duplicate", original.triggerEventId());

		List<TriggerEventView> events = registry.listByScheduleId("sch-1", 10);
		assertEquals(2, events.size());
		assertEquals(duplicate.triggerEventId(), events.get(0).triggerEventId());
		assertEquals("DUPLICATE_SUPPRESSED", events.get(0).decisionStatus());
		assertEquals("NOT_STARTED", events.get(0).launchStatus());
		assertEquals(original.triggerEventId(), events.get(0).duplicateOfTriggerEventId());
	}
}
