package com.etl.runner;

import com.etl.config.RunConfigurationMetadata;
import com.etl.exception.FactoryException;
import com.etl.logging.RunLoggingContext;
import com.etl.runtime.job.JobRecoveryPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobExecutionException;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.launch.JobLauncher;

import java.net.URISyntaxException;
import java.time.LocalDate;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EtlJobRunnerTest {

    private static final String CUSTOMER_LOAD_JOB_CONFIG = customerLoadJobConfigPath();

    @AfterEach
    void tearDown() {
        RunLoggingContext.clearAll();
    }

    @Test
    void runUsesSanitizedScenarioNameInDailyLogKey() throws Exception {
        JobLauncher jobLauncher = mock(JobLauncher.class);
        Job etlJob = mock(Job.class);
        JobExecution jobExecution = mock(JobExecution.class);
        org.mockito.ArgumentCaptor<JobParameters> parametersCaptor = org.mockito.ArgumentCaptor.forClass(JobParameters.class);
        when(jobExecution.getStatus()).thenReturn(BatchStatus.COMPLETED);
        when(jobLauncher.run(eq(etlJob), any(JobParameters.class))).thenReturn(jobExecution);

        RunConfigurationMetadata metadata = new RunConfigurationMetadata(
                "Customer Load",
                CUSTOMER_LOAD_JOB_CONFIG,
                false,
                "customer-load-main-flow",
                "default-subflow",
                JobRecoveryPolicy.RERUN_FROM_START,
                List.of(step("customers-step", "Customers", "Customers"))
        );

        EtlJobRunner runner = new EtlJobRunner(jobLauncher, etlJob, metadata);
        runner.run();

        assertEquals(0, runner.processExitCode());
        verify(jobLauncher).run(eq(etlJob), parametersCaptor.capture());
        JobParameters jobParameters = parametersCaptor.getValue();

        assertEquals("Customer Load", jobParameters.getString("scenario"));
        assertEquals(LocalDate.now() + "/Customer_Load", jobParameters.getString("scenarioLogKey"));
        assertEquals("customer-load-main-flow", jobParameters.getString("mainFlow"));
        assertEquals("default-subflow", jobParameters.getString("subFlow"));
        assertEquals("rerun-from-start", jobParameters.getString("recoveryPolicy"));
        assertEquals("explicit-job", jobParameters.getString("runMode"));
        assertTrue(jobParameters.getString("runCorrelationId").matches("\\d{8}-\\d{6}-\\d{3}"));
        assertNull(MDC.get(RunLoggingContext.SCENARIO));
        assertNull(MDC.get(RunLoggingContext.SCENARIO_LOG_KEY));
        assertNull(MDC.get(RunLoggingContext.RUN_CORRELATION_ID));
        assertNull(MDC.get(RunLoggingContext.MAIN_FLOW));
        assertNull(MDC.get(RunLoggingContext.SUB_FLOW));
        assertNull(MDC.get(RunLoggingContext.RECOVERY_POLICY));
    }

    @Test
    void unsuccessfulBatchExecutionSetsNonzeroWorkerExitCode() throws Exception {
      JobLauncher jobLauncher = mock(JobLauncher.class);
      Job etlJob = mock(Job.class);
      JobExecution jobExecution = mock(JobExecution.class);
      when(jobExecution.getStatus()).thenReturn(BatchStatus.FAILED);
      when(jobLauncher.run(eq(etlJob), any(JobParameters.class))).thenReturn(jobExecution);

      RunConfigurationMetadata metadata = new RunConfigurationMetadata(
          "Customer Load",
          CUSTOMER_LOAD_JOB_CONFIG,
          false,
          "customer-load-main-flow",
          "default-subflow",
          JobRecoveryPolicy.RERUN_FROM_START,
          List.of(step("customers-step", "Customers", "Customers"))
      );

      EtlJobRunner runner = new EtlJobRunner(jobLauncher, etlJob, metadata);
      runner.run();

      assertEquals(1, runner.processExitCode());
    }

  @Test
  void runWrapsLaunchFailuresWithFailureCategory() throws Exception {
    JobLauncher jobLauncher = mock(JobLauncher.class);
    Job etlJob = mock(Job.class);
    FactoryException launchFailure = new FactoryException("reader factory failed");
    when(jobLauncher.run(eq(etlJob), any(JobParameters.class))).thenThrow(launchFailure);

    RunConfigurationMetadata metadata = new RunConfigurationMetadata(
        "Customer Load",
        CUSTOMER_LOAD_JOB_CONFIG,
        false,
        "customer-load-main-flow",
        "default-subflow",
        JobRecoveryPolicy.RERUN_FROM_START,
        List.of(step("customers-step", "Customers", "Customers"))
    );

    EtlJobRunner runner = new EtlJobRunner(jobLauncher, etlJob, metadata);
    JobExecutionException exception = assertThrows(JobExecutionException.class, runner::run);

    assertTrue(exception.getMessage().contains("failureCategory=factory"));
    assertSame(launchFailure, exception.getCause());
  }

    private static com.etl.config.job.JobConfig.JobStepConfig step(String name, String source, String target) {
        com.etl.config.job.JobConfig.JobStepConfig step = new com.etl.config.job.JobConfig.JobStepConfig();
        step.setName(name);
        step.setSource(source);
        step.setTarget(target);
        return step;
    }

    private static String customerLoadJobConfigPath() {
        String resourceName = "config-jobs/customer-load/job-config.yaml";
        try {
            return Path.of(Objects.requireNonNull(
                    EtlJobRunnerTest.class.getClassLoader().getResource(resourceName),
                    () -> "Missing test resource: " + resourceName
            ).toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Failed to resolve test resource: " + resourceName, e);
        }
    }
}


