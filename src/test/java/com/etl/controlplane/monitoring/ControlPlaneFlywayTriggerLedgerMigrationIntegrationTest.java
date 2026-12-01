package com.etl.controlplane.monitoring;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlPlaneFlywayTriggerLedgerMigrationIntegrationTest {

	@Test
	void createsTriggerEventLaunchLedgerInSingleV2Migration() throws Exception {
		String databaseName = "controlplane-trigger-ledger-" + UUID.randomUUID().toString().replace("-", "");
		String url = "jdbc:h2:mem:" + databaseName + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";

		Flyway.configure()
				.dataSource(url, "sa", "")
				.locations("classpath:db/migration/controlplane/mysql")
				.target(MigrationVersion.fromVersion("1.1"))
				.load()
				.migrate();

		try (Connection connection = DriverManager.getConnection(url, "sa", "");
		     Statement statement = connection.createStatement()) {
			statement.executeUpdate("""
					INSERT INTO controlplane_trigger_event
						(trigger_event_pk, trigger_source_pk, trigger_event_id, job_key, decision_status, requested_at, trigger_origin)
					VALUES (501, 1, 'te-ledger-501', 'customer-load', 'ACCEPTED', CURRENT_TIMESTAMP, 'MANUAL')
					""");
		}

		Flyway.configure()
				.dataSource(url, "sa", "")
				.locations("classpath:db/migration/controlplane/mysql")
				.load()
				.migrate();

		try (Connection connection = DriverManager.getConnection(url, "sa", "");
		     Statement statement = connection.createStatement();
		     ResultSet resultSet = statement.executeQuery("""
				     SELECT launch_status, claim_id, active_run_guard_enabled,
				            duplicate_of_trigger_event_pk
				     FROM controlplane_trigger_event
				     WHERE trigger_event_id = 'te-ledger-501'
				     """)) {
			assertTrue(resultSet.next());
			assertEquals("NOT_STARTED", resultSet.getString("launch_status"));
			assertNull(resultSet.getString("claim_id"));
			assertFalse(resultSet.getBoolean("active_run_guard_enabled"));
			assertNull(resultSet.getObject("duplicate_of_trigger_event_pk"));
		}

		try (Connection connection = DriverManager.getConnection(url, "sa", "");
		     Statement statement = connection.createStatement();
		     ResultSet resultSet = statement.executeQuery("""
				     SELECT COUNT(*) FROM information_schema.tables
				     WHERE table_name = 'CONTROLPLANE_JOB_LAUNCH_GUARD'
				     """)) {
			assertTrue(resultSet.next());
			assertEquals(0, resultSet.getInt(1));
		}
	}
}
