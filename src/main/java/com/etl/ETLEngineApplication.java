package com.etl;

import com.etl.controlplane.ControlPlaneApiApplication;
import com.etl.runner.EtlJobRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

/**
 * Spring Boot bootstrap entry point for the ETL runtime.
 *
 * <p>The application starts the container, resolves one selected runtime configuration,
 * launches the Spring Batch job, and then exits with the resulting process code. It is a
 * thin bootstrapping shell; operational behavior lives in the runtime/config beans rather
 * than in this class.</p>
 */
@SpringBootApplication
@ComponentScan(excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = ControlPlaneApiApplication.class))
public class ETLEngineApplication {

	public static void main(String[] args) {
		ConfigurableApplicationContext context = SpringApplication.run(ETLEngineApplication.class, args);
		int jobExitCode = context.getBean(EtlJobRunner.class).processExitCode();
		int exitCode = SpringApplication.exit(context, () -> jobExitCode);
		System.exit(exitCode);
	}

}
