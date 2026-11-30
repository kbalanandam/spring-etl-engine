package com.etl.controlplane.api;

import com.etl.controlplane.jobs.SelectedJobLaunchService;
import com.etl.controlplane.schedules.ScheduleService;
import com.etl.controlplane.schedules.ScheduleValidationException;
import com.etl.controlplane.schedules.ScheduleView;
import com.etl.controlplane.triggers.TriggerEventRegistry;
import com.etl.controlplane.triggers.TriggerEventView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.http.HttpStatusCode.valueOf;
import static org.springframework.http.HttpStatus.ACCEPTED;

@WebMvcTest(ScheduleController.class)
@AutoConfigureMockMvc
@Import({ScheduleResponseMapper.class, ScheduleApiLimitPolicy.class, ScheduleControllerAdvice.class})
@TestPropertySource(properties = "spring.main.web-application-type=servlet")
class ScheduleControllerTest {

	@Autowired
	private MockMvc mockMvc;

	@MockitoBean
	private ScheduleService scheduleService;

	@MockitoBean
	private TriggerEventRegistry triggerEventRegistry;

	@MockitoBean
	private SelectedJobLaunchService selectedJobLaunchService;

	@Autowired
	private ScheduleResponseMapper scheduleResponseMapper;

	@Autowired
	private ScheduleApiLimitPolicy scheduleApiLimitPolicy;

	@Test
	void listsSchedulesWithDefaultLimit() throws Exception {
		when(scheduleService.list(eq(25))).thenReturn(List.of(schedule("sch-1", "daily-customers")));

		mockMvc.perform(get("/api/v1/schedules"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items[0].scheduleId").value("sch-1"))
				.andExpect(jsonPath("$.items[0].lastAcceptedDueAt").isEmpty())
				.andExpect(jsonPath("$.items[0].nextDueAt").exists())
				.andExpect(jsonPath("$.page").value(0))
				.andExpect(jsonPath("$.size").value(25));

		verify(scheduleService).list(eq(25));
	}

	@Test
	void returnsScheduleById() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));

		mockMvc.perform(get("/api/v1/schedules/sch-1"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.scheduleKey").value("daily-customers"))
				.andExpect(jsonPath("$.lastAcceptedDueAt").isEmpty())
				.andExpect(jsonPath("$.nextDueAt").exists());
	}

	@Test
	void createsSchedule() throws Exception {
		when(scheduleService.createSchedule(eq("daily-customers"), eq("customer-load"), eq("0 0 * * *"), eq("UTC"), eq(true), eq("daily")))
				.thenReturn(schedule("sch-1", "daily-customers"));

		mockMvc.perform(post("/api/v1/schedules")
						.contentType("application/json")
						.content("{\"scheduleKey\":\"daily-customers\",\"selectedJobKey\":\"customer-load\",\"expression\":\"0 0 * * *\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"daily\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.scheduleId").value("sch-1"))
				.andExpect(jsonPath("$.nextDueAt").exists());
	}

	@Test
	void updatesSchedule() throws Exception {
		when(scheduleService.updateSchedule(eq("sch-1"), eq("customer-load"), eq("0 15 * * *"), eq("UTC"), eq(true), eq("updated")))
				.thenReturn(Optional.of(schedule("sch-1", "daily-customers")));

		mockMvc.perform(put("/api/v1/schedules/sch-1")
						.contentType("application/json")
						.content("{\"selectedJobKey\":\"customer-load\",\"expression\":\"0 15 * * *\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"updated\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.scheduleId").value("sch-1"))
				.andExpect(jsonPath("$.nextDueAt").exists());
	}

	@Test
	void returnsValidationReasonForCreateBadRequest() throws Exception {
		when(scheduleService.createSchedule(eq("daily-customers"), eq("customer-load"), eq("bad"), eq("UTC"), eq(true), eq("daily")))
				.thenThrow(new ScheduleValidationException("invalid_expression", "Schedule expression is invalid."));

		mockMvc.perform(post("/api/v1/schedules")
						.contentType("application/json")
						.content("{\"scheduleKey\":\"daily-customers\",\"selectedJobKey\":\"customer-load\",\"expression\":\"bad\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"daily\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.reason").value("invalid_expression"));
	}

	@Test
	void returnsSafeInternalErrorPayloadForUnexpectedRuntimeFailure() throws Exception {
		when(scheduleService.createSchedule(eq("daily-customers"), eq("customer-load"), eq("0 0 * * *"), eq("UTC"), eq(true), eq("daily")))
				.thenThrow(new RuntimeException("database down"));

		mockMvc.perform(post("/api/v1/schedules")
						.contentType("application/json")
						.content("{\"scheduleKey\":\"daily-customers\",\"selectedJobKey\":\"customer-load\",\"expression\":\"0 0 * * *\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"daily\"}"))
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.reason").value("internal_error"))
				.andExpect(jsonPath("$.message").value("Unexpected schedule API error."));
	}

	@Test
	void returnsSafeInternalErrorPayloadForUnexpectedRuntimeFailureOnUpdate() throws Exception {
		when(scheduleService.updateSchedule(eq("sch-1"), eq("customer-load"), eq("0 15 * * *"), eq("UTC"), eq(true), eq("updated")))
				.thenThrow(new RuntimeException("database down"));

		mockMvc.perform(put("/api/v1/schedules/sch-1")
						.contentType("application/json")
						.content("{\"selectedJobKey\":\"customer-load\",\"expression\":\"0 15 * * *\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"updated\"}"))
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.reason").value("internal_error"))
				.andExpect(jsonPath("$.message").value("Unexpected schedule API error."));
	}

	@Test
	void preservesExplicitResponseStatusExceptionFromServiceLayer() throws Exception {
		when(scheduleService.createSchedule(eq("daily-customers"), eq("customer-load"), eq("0 0 * * *"), eq("UTC"), eq(true), eq("daily")))
				.thenThrow(new ResponseStatusException(valueOf(463), "custom schedule guardrail"));

		mockMvc.perform(post("/api/v1/schedules")
						.contentType("application/json")
						.content("{\"scheduleKey\":\"daily-customers\",\"selectedJobKey\":\"customer-load\",\"expression\":\"0 0 * * *\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"daily\"}"))
				.andExpect(status().is(463))
				.andExpect(jsonPath("$.reason").value("status_error"))
				.andExpect(jsonPath("$.message").value("custom schedule guardrail"));
	}

	@Test
	void returnsConflictWhenCreateScheduleAlreadyExists() throws Exception {
		when(scheduleService.createSchedule(eq("daily-customers"), eq("customer-load"), eq("0 0 * * *"), eq("UTC"), eq(true), eq("daily")))
				.thenThrow(new IllegalStateException("duplicate schedule"));

		mockMvc.perform(post("/api/v1/schedules")
						.contentType("application/json")
						.content("{\"scheduleKey\":\"daily-customers\",\"selectedJobKey\":\"customer-load\",\"expression\":\"0 0 * * *\",\"timezone\":\"UTC\",\"enabled\":true,\"description\":\"daily\"}"))
				.andExpect(status().isConflict());
	}

	@Test
	void returnsValidationReasonForUpdateBadRequest() throws Exception {
		when(scheduleService.updateSchedule(eq("sch-1"), eq("customer-load"), eq("0 15 * * *"), eq("Bad/Timezone"), eq(true), eq("updated")))
				.thenThrow(new ScheduleValidationException("invalid_timezone", "Schedule timezone is invalid."));

		mockMvc.perform(put("/api/v1/schedules/sch-1")
						.contentType("application/json")
						.content("{\"selectedJobKey\":\"customer-load\",\"expression\":\"0 15 * * *\",\"timezone\":\"Bad/Timezone\",\"enabled\":true,\"description\":\"updated\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.reason").value("invalid_timezone"));
	}

	@Test
	void performsStateChange() throws Exception {
		when(scheduleService.pause(eq("sch-1"))).thenReturn(Optional.of(new ScheduleView(
				"sch-1", "daily-customers", "customer-load", "0 0 * * *", "UTC", true, true, "daily",
				LocalDateTime.parse("2026-05-28T08:00:00"), LocalDateTime.parse("2026-05-28T09:00:00"), null, null
		)));

		mockMvc.perform(post("/api/v1/schedules/sch-1:pause"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.scheduleId").value("sch-1"))
				.andExpect(jsonPath("$.paused").value(true));
	}

	@Test
	void returnsScheduleTriggerEvents() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(0), eq(20))).thenReturn(List.of(
				new TriggerEventView("te-1", "customer-load", "ACCEPTED", "schedule_tick", "scheduler", Instant.parse("2026-05-28T10:00:00Z"), null, "accepted")
		));
		when(triggerEventRegistry.countByScheduleId(eq("sch-1"))).thenReturn(1L);

		mockMvc.perform(get("/api/v1/schedules/sch-1/trigger-events"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items[0].triggerEventId").value("te-1"))
				.andExpect(jsonPath("$.size").value(20));

		verify(triggerEventRegistry).listByScheduleId(eq("sch-1"), eq(0), eq(20));
		verify(triggerEventRegistry).countByScheduleId(eq("sch-1"));
	}

	@Test
	void returnsNotFoundForScheduleTriggerEventsWhenScheduleMissing() throws Exception {
		when(scheduleService.findByScheduleId(eq("missing"))).thenReturn(Optional.empty());

		mockMvc.perform(get("/api/v1/schedules/missing/trigger-events"))
				.andExpect(status().isNotFound());
	}

	@Test
	void clampsScheduleTriggerEventsLimit() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(0), eq(200))).thenReturn(List.of());
		when(triggerEventRegistry.countByScheduleId(eq("sch-1"))).thenReturn(0L);

		mockMvc.perform(get("/api/v1/schedules/sch-1/trigger-events").param("limit", "999"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.size").value(200));

		verify(triggerEventRegistry).listByScheduleId(eq("sch-1"), eq(0), eq(200));
	}

	@Test
	void supportsScheduleTriggerEventsPageAndSize() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(10), eq(10))).thenReturn(List.of());
		when(triggerEventRegistry.countByScheduleId(eq("sch-1"))).thenReturn(37L);

		mockMvc.perform(get("/api/v1/schedules/sch-1/trigger-events")
				.param("page", "1")
				.param("size", "10"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.page").value(1))
				.andExpect(jsonPath("$.size").value(10))
				.andExpect(jsonPath("$.totalItems").value(37));

		verify(triggerEventRegistry).listByScheduleId(eq("sch-1"), eq(10), eq(10));
		verify(triggerEventRegistry).countByScheduleId(eq("sch-1"));
	}

	@Test
	void triggersNowForScheduleAndRecordsScheduleScopedEvent() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(5))).thenReturn(List.of());
		when(triggerEventRegistry.recordAcceptedForSchedule(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), org.mockito.ArgumentMatchers.contains("Schedule trigger request accepted for scheduleId='sch-1'")))
				.thenReturn(new TriggerEventView("te-2", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now(), null, "accepted", "SCHEDULE"));
		when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-2")))
				.thenReturn(new SelectedJobLaunchService.LaunchResult(true, "Worker launch started [pid=1234]."));

		mockMvc.perform(post("/api/v1/schedules/sch-1:trigger-now")
						.contentType("application/json")
						.content("{\"reason\":\"manual_operator_request\",\"requestedBy\":\"operator-ui\"}"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.decisionStatus").value("ACCEPTED"))
				.andExpect(jsonPath("$.triggerEventId").value("te-2"));

		verify(triggerEventRegistry).recordAcceptedForSchedule(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), org.mockito.ArgumentMatchers.anyString());
		verify(selectedJobLaunchService).launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-2"));
	}

	@Test
	void suppressesDuplicateScheduleTriggerWithinWindow() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(5))).thenReturn(List.of(
				new TriggerEventView("te-1", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now(), null, "accepted", "SCHEDULE")
		));
		when(triggerEventRegistry.recordDuplicateSuppressed(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"),
				eq("operator-ui"), org.mockito.ArgumentMatchers.anyString(), eq("te-1")))
				.thenReturn(new TriggerEventView("te-duplicate", "customer-load", "DUPLICATE_SUPPRESSED",
						"manual_operator_request", "operator-ui", Instant.now(), null, "suppressed", "SCHEDULE"));

		mockMvc.perform(post("/api/v1/schedules/sch-1:trigger-now")
						.contentType("application/json")
						.content("{\"reason\":\"manual_operator_request\",\"requestedBy\":\"operator-ui\"}"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.decisionStatus").value("DUPLICATE_SUPPRESSED"))
				.andExpect(jsonPath("$.triggerEventId").value("te-duplicate"));

		verify(selectedJobLaunchService, org.mockito.Mockito.never()).launchSelectedJob(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
	}

	@Test
	void suppressesDuplicateScheduleTriggerWhenDatabaseTimestampRoundsSlightlyIntoFuture() throws Exception {
		Instant now = Instant.parse("2026-06-24T09:15:00Z");
		ScheduleController controller = new ScheduleController(
				scheduleService,
				triggerEventRegistry,
				selectedJobLaunchService,
				scheduleResponseMapper,
				scheduleApiLimitPolicy,
				Clock.fixed(now, ZoneOffset.UTC)
		);
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(5))).thenReturn(List.of(
				new TriggerEventView("te-rounded", "customer-load", "ACCEPTED", "s3-live-test", "operator-ui",
						now.plusMillis(500), null, "accepted", "SCHEDULE")
		));
		when(triggerEventRegistry.recordDuplicateSuppressed(eq("sch-1"), eq("customer-load"), eq("s3-live-test"),
				eq("operator-ui"), org.mockito.ArgumentMatchers.anyString(), eq("te-rounded")))
				.thenReturn(new TriggerEventView("te-rounded-duplicate", "customer-load", "DUPLICATE_SUPPRESSED",
						"s3-live-test", "operator-ui", now, null, "suppressed", "SCHEDULE"));

		var response = controller.triggerNow("sch-1", new TriggerNowRequest("s3-live-test", "operator-ui"));

		assertEquals(ACCEPTED, response.getStatusCode());
		assertEquals("DUPLICATE_SUPPRESSED", response.getBody().decisionStatus());
		assertEquals("te-rounded-duplicate", response.getBody().triggerEventId());
		verify(selectedJobLaunchService, org.mockito.Mockito.never()).launchSelectedJob(
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
	}

	@Test
	void doesNotSuppressScheduleTriggerWhenExistingEventIsFutureDated() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(5))).thenReturn(List.of(
				new TriggerEventView("te-future", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now().plusSeconds(10), null, "accepted", "SCHEDULE")
		));
		when(triggerEventRegistry.recordAcceptedForSchedule(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), org.mockito.ArgumentMatchers.anyString()))
				.thenReturn(new TriggerEventView("te-4", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now(), null, "accepted", "SCHEDULE"));
		when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-4")))
				.thenReturn(new SelectedJobLaunchService.LaunchResult(true, "Worker launch started [pid=1234]."));

		mockMvc.perform(post("/api/v1/schedules/sch-1:trigger-now")
						.contentType("application/json")
						.content("{\"reason\":\"manual_operator_request\",\"requestedBy\":\"operator-ui\"}"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.decisionStatus").value("ACCEPTED"))
				.andExpect(jsonPath("$.triggerEventId").value("te-4"))
				.andExpect(jsonPath("$.message", containsString("future requestedAt timestamp")));

		verify(triggerEventRegistry).recordAcceptedForSchedule(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), org.mockito.ArgumentMatchers.anyString());
		verify(selectedJobLaunchService).launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-4"));
	}

	@Test
	void returnsLaunchSkippedWhenScheduleTriggerAcceptedButWorkerDidNotStart() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(5))).thenReturn(List.of());
		when(triggerEventRegistry.recordAcceptedForSchedule(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), org.mockito.ArgumentMatchers.anyString()))
				.thenReturn(new TriggerEventView("te-3", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now(), null, "accepted", "SCHEDULE"));
		when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-3")))
				.thenReturn(new SelectedJobLaunchService.LaunchResult(false, "Worker launch skipped because an execution is already running."));

		mockMvc.perform(post("/api/v1/schedules/sch-1:trigger-now")
						.contentType("application/json")
						.content("{\"reason\":\"manual_operator_request\",\"requestedBy\":\"operator-ui\"}"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.decisionStatus").value("LAUNCH_SKIPPED"))
				.andExpect(jsonPath("$.triggerEventId").value("te-3"));

		verify(selectedJobLaunchService).launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-3"));
	}

	@Test
	void rejectsManualScheduleTriggerWhenSelectedJobAlreadyHasActiveRun() throws Exception {
		when(scheduleService.findByScheduleId(eq("sch-1"))).thenReturn(Optional.of(schedule("sch-1", "daily-customers")));
		when(triggerEventRegistry.listByScheduleId(eq("sch-1"), eq(5))).thenReturn(List.of());
		when(triggerEventRegistry.recordAcceptedForSchedule(eq("sch-1"), eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), org.mockito.ArgumentMatchers.anyString()))
				.thenReturn(new TriggerEventView("te-active-run", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now(), null, "accepted", "SCHEDULE"));
		when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("SCHEDULE"), eq("sch-1"), eq("te-active-run")))
				.thenReturn(new SelectedJobLaunchService.LaunchResult(false, "An active run exists.", "ALREADY_RUNNING"));

		mockMvc.perform(post("/api/v1/schedules/sch-1:trigger-now")
						.contentType("application/json")
						.content("{\"reason\":\"manual_operator_request\",\"requestedBy\":\"operator-ui\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.decisionStatus").value("ALREADY_RUNNING"))
				.andExpect(jsonPath("$.triggerEventId").value("te-active-run"));
	}

	private ScheduleView schedule(String id, String key) {
		return new ScheduleView(
				id,
				key,
				"customer-load",
				"0 0 * * *",
				"UTC",
				true,
				false,
				"daily",
				LocalDateTime.parse("2026-05-28T08:00:00"),
				LocalDateTime.parse("2026-05-28T09:00:00"),
				null,
				null
		);
	}
}
