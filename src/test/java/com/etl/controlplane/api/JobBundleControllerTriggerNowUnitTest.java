package com.etl.controlplane.api;

import com.etl.controlplane.jobs.JobBundleReadModelService;
import com.etl.controlplane.jobs.JobBundleSummaryView;
import com.etl.controlplane.jobs.SelectedJobLaunchService;
import com.etl.controlplane.monitoring.RunSummaryReadModelService;
import com.etl.controlplane.triggers.TriggerEventRegistry;
import com.etl.controlplane.triggers.TriggerEventView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JobBundleControllerTriggerNowUnitTest {

    @Mock
    private JobBundleReadModelService jobBundleReadModelService;

    @Mock
    private RunSummaryReadModelService runSummaryReadModelService;

    @Mock
    private TriggerEventRegistry triggerEventRegistry;

    @Mock
    private SelectedJobLaunchService selectedJobLaunchService;

    @Test
    void suppressesDuplicateInsideWindowUsingInjectedClock() {
        Instant now = Instant.parse("2026-06-24T09:15:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService,
                fixedClock
        );

        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenReturn(List.of(
                new TriggerEventView(
                        "te-existing",
                        "customer-load",
                        "ACCEPTED",
                        "manual_operator_request",
                        "operator-ui",
                        now.minusSeconds(3),
                        null,
                        "accepted"
                )
        ));
        when(triggerEventRegistry.recordDuplicateSuppressed(eq(null), eq("customer-load"), eq("manual_operator_request"),
                eq("operator-ui"), anyString(), eq("te-existing")))
                .thenReturn(new TriggerEventView("te-suppressed", "customer-load", "DUPLICATE_SUPPRESSED",
                        "manual_operator_request", "operator-ui", now, null, "suppressed"));

        var response = controller.triggerNow("customer-load", new TriggerNowRequest("manual_operator_request", "operator-ui"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        TriggerNowDecisionResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("DUPLICATE_SUPPRESSED", body.decisionStatus());
        assertEquals("te-suppressed", body.triggerEventId());
        verify(triggerEventRegistry).recordDuplicateSuppressed(eq(null), eq("customer-load"), eq("manual_operator_request"),
                eq("operator-ui"), anyString(), eq("te-existing"));
        verify(triggerEventRegistry, never()).recordAccepted(anyString(), anyString(), anyString(), anyString());
        verify(selectedJobLaunchService, never()).launchSelectedJob(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void suppressesDuplicateWhenDatabaseTimestampRoundsSlightlyIntoFuture() {
        Instant now = Instant.parse("2026-06-24T09:15:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService,
                fixedClock
        );

        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenReturn(List.of(
                new TriggerEventView(
                        "te-rounded",
                        "customer-load",
                        "ACCEPTED",
                        "s3-live-test",
                        "operator-ui",
                        now.plusMillis(500),
                        null,
                        "accepted"
                )
        ));
        when(triggerEventRegistry.recordDuplicateSuppressed(eq(null), eq("customer-load"), eq("s3-live-test"),
                eq("operator-ui"), anyString(), eq("te-rounded")))
                .thenReturn(new TriggerEventView("te-rounded-duplicate", "customer-load", "DUPLICATE_SUPPRESSED",
                        "s3-live-test", "operator-ui", now, null, "suppressed"));

        var response = controller.triggerNow("customer-load", new TriggerNowRequest("s3-live-test", "operator-ui"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        TriggerNowDecisionResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("DUPLICATE_SUPPRESSED", body.decisionStatus());
        assertEquals("te-rounded-duplicate", body.triggerEventId());
        verify(triggerEventRegistry).recordDuplicateSuppressed(eq(null), eq("customer-load"), eq("s3-live-test"),
                eq("operator-ui"), anyString(), eq("te-rounded"));
        verify(triggerEventRegistry, never()).recordAccepted(anyString(), anyString(), anyString(), anyString());
        verify(selectedJobLaunchService, never()).launchSelectedJob(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void acceptsTriggerOutsideWindowUsingInjectedClock() {
        Instant now = Instant.parse("2026-06-24T09:15:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService,
                fixedClock
        );

        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenReturn(List.of(
                new TriggerEventView(
                        "te-old",
                        "customer-load",
                        "ACCEPTED",
                        "manual_operator_request",
                        "operator-ui",
                        now.minusSeconds(6),
                        null,
                        "accepted"
                )
        ));
        when(triggerEventRegistry.recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString()))
                .thenReturn(new TriggerEventView(
                        "te-new",
                        "customer-load",
                        "ACCEPTED",
                        "manual_operator_request",
                        "operator-ui",
                        now,
                        null,
                        "accepted"
                ));
        when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("MANUAL"), eq(null), eq("te-new")))
                .thenReturn(new SelectedJobLaunchService.LaunchResult(true, "Worker launch started [pid=5555]."));

        var response = controller.triggerNow("customer-load", new TriggerNowRequest("manual_operator_request", "operator-ui"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        TriggerNowDecisionResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("ACCEPTED", body.decisionStatus());
        assertEquals("te-new", body.triggerEventId());
        verify(triggerEventRegistry).recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString());
        verify(selectedJobLaunchService).launchSelectedJob(eq("customer-load"), eq("MANUAL"), eq(null), eq("te-new"));
    }

    @Test
    void acceptsTriggerWhenMostRecentEventIsFutureDated() {
        Instant now = Instant.parse("2026-06-24T09:15:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService,
                fixedClock
        );

        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenReturn(List.of(
                new TriggerEventView(
                        "te-future",
                        "customer-load",
                        "ACCEPTED",
                        "manual_operator_request",
                        "operator-ui",
                        now.plusSeconds(10),
                        null,
                        "accepted"
                )
        ));
        when(triggerEventRegistry.recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString()))
                .thenReturn(new TriggerEventView(
                        "te-new",
                        "customer-load",
                        "ACCEPTED",
                        "manual_operator_request",
                        "operator-ui",
                        now,
                        null,
                        "accepted"
                ));
        when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("MANUAL"), eq(null), eq("te-new")))
                .thenReturn(new SelectedJobLaunchService.LaunchResult(true, "Worker launch started [pid=5555]."));

        var response = controller.triggerNow("customer-load", new TriggerNowRequest("manual_operator_request", "operator-ui"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        TriggerNowDecisionResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("ACCEPTED", body.decisionStatus());
        assertEquals("te-new", body.triggerEventId());
        assertTrue(body.message().contains("future requestedAt timestamp"));
        verify(triggerEventRegistry).recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString());
        verify(selectedJobLaunchService).launchSelectedJob(eq("customer-load"), eq("MANUAL"), eq(null), eq("te-new"));
    }

    @Test
    void returnsLaunchSkippedWhenTriggerAcceptedButWorkerDidNotStart() {
        Instant now = Instant.parse("2026-06-24T09:15:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService,
                fixedClock
        );

        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenReturn(List.of());
        when(triggerEventRegistry.recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString()))
                .thenReturn(new TriggerEventView(
                        "te-new",
                        "customer-load",
                        "ACCEPTED",
                        "manual_operator_request",
                        "operator-ui",
                        now,
                        null,
                        "accepted"
                ));
        when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("MANUAL"), eq(null), eq("te-new")))
                .thenReturn(new SelectedJobLaunchService.LaunchResult(false, "Worker launch skipped because an execution is already running."));

        var response = controller.triggerNow("customer-load", new TriggerNowRequest("manual_operator_request", "operator-ui"));

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        TriggerNowDecisionResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("LAUNCH_SKIPPED", body.decisionStatus());
        assertEquals("te-new", body.triggerEventId());
        verify(triggerEventRegistry).recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString());
        verify(selectedJobLaunchService).launchSelectedJob(eq("customer-load"), eq("MANUAL"), eq(null), eq("te-new"));
    }

    @Test
    void returnsConflictWhenSelectedJobAlreadyHasAnActiveLaunch() {
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService
        );
        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenReturn(List.of());
        when(triggerEventRegistry.recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString()))
                .thenReturn(new TriggerEventView("te-running", "customer-load", "ACCEPTED", "manual_operator_request", "operator-ui", Instant.now(), null, "accepted"));
        when(selectedJobLaunchService.launchSelectedJob(eq("customer-load"), eq("MANUAL"), isNull(), eq("te-running")))
                .thenReturn(new SelectedJobLaunchService.LaunchResult(false, "An active run exists.", "ALREADY_RUNNING"));

        var response = controller.triggerNow("customer-load", new TriggerNowRequest("manual_operator_request", "operator-ui"));

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("ALREADY_RUNNING", response.getBody().decisionStatus());
    }

    @Test
    void releasesUnresolvedClaimOnlyWithExplicitWorkerStoppedConfirmation() {
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService
        );
        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(selectedJobLaunchService.releaseActiveRun(eq("customer-load"), eq("operator"), eq("worker verified stopped"), eq(true)))
                .thenReturn(new SelectedJobLaunchService.ActiveRunReleaseResult(true, "ACTIVE_RUN_RELEASED", "released", "te-release"));

        var response = controller.releaseActiveRun(
                "customer-load",
                new ActiveRunReleaseRequest("operator", "worker verified stopped", true));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("ACTIVE_RUN_RELEASED", response.getBody().decisionStatus());
        assertEquals("te-release", response.getBody().triggerEventId());
    }

    @Test
    void blocksLaunchWhenTriggerRegistryIsUnavailable() {
        Instant now = Instant.parse("2026-06-24T09:15:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        JobBundleController controller = new JobBundleController(
                jobBundleReadModelService,
                runSummaryReadModelService,
                triggerEventRegistry,
                selectedJobLaunchService,
                fixedClock
        );

        when(jobBundleReadModelService.findBundle(eq("customer-load"))).thenReturn(Optional.of(sampleBundle()));
        when(triggerEventRegistry.listByJobKey(eq("customer-load"), eq(5))).thenThrow(new IllegalStateException("registry unavailable"));
        when(triggerEventRegistry.recordAccepted(eq("customer-load"), eq("manual_operator_request"), eq("operator-ui"), anyString()))
                .thenThrow(new IllegalStateException("write unavailable"));
        var response = controller.triggerNow("customer-load", new TriggerNowRequest("manual_operator_request", "operator-ui"));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        TriggerNowDecisionResponse body = response.getBody();
        assertNotNull(body);
        assertEquals("TRIGGER_EVENT_UNAVAILABLE", body.decisionStatus());
        assertEquals(null, body.triggerEventId());
        verify(selectedJobLaunchService, never()).launchSelectedJob(anyString(), anyString(), anyString(), anyString());
    }

    private JobBundleSummaryView sampleBundle() {
        return new JobBundleSummaryView(
                "customer-load",
                "Customer Load",
                "src/main/resources/config-jobs/customer-load/job-config.yaml",
                "READY",
                List.of()
        );
    }
}
