package com.etl.controlplane.monitoring;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlPlaneFlywayMigrationScriptsTest {

    @Test
    void mysqlControlplaneFlywayBaselineExistsWithRetainedSchemaAndSeedData() throws IOException {
        String sql = normalizedSql(Path.of("src", "main", "resources", "db", "migration", "controlplane", "mysql", "V1__controlplane_baseline.sql"));

        assertAll(
                () -> assertTrue(sql.contains("create table controlplane_schedule")),
                () -> assertTrue(sql.contains("create table controlplane_trigger_source")),
                () -> assertTrue(sql.contains("create table controlplane_run_summary")),
                () -> assertTrue(sql.contains("create table controlplane_log_checkpoint")),
                () -> assertTrue(sql.contains("insert into controlplane_trigger_source")),
                () -> assertTrue(sql.contains("insert into controlplane_pk_sequence"))
        );
    }

    @Test
    void sqlServerControlplaneFlywayBaselineExistsWithRetainedSchemaAndSeedData() throws IOException {
        String sql = normalizedSql(Path.of("src", "main", "resources", "db", "migration", "controlplane", "mssql", "V1__controlplane_baseline.sql"));

        assertAll(
                () -> assertTrue(sql.contains("create table dbo.controlplane_schedule")),
                () -> assertTrue(sql.contains("create table dbo.controlplane_trigger_source")),
                () -> assertTrue(sql.contains("create table dbo.controlplane_run_summary")),
                () -> assertTrue(sql.contains("create table dbo.controlplane_log_checkpoint")),
                () -> assertTrue(sql.contains("insert into dbo.controlplane_trigger_source")),
                () -> assertTrue(sql.contains("insert into dbo.controlplane_pk_sequence"))
        );
    }

    @Test
    void vendorSpringBatchFlywayBaselinesExist() throws IOException {
        String mysqlSql = normalizedSql(Path.of("src", "main", "resources", "db", "migration", "controlplane", "mysql", "V1_1__spring_batch_metadata.sql"));
        String mssqlSql = normalizedSql(Path.of("src", "main", "resources", "db", "migration", "controlplane", "mssql", "V1_1__spring_batch_metadata.sql"));

        assertAll(
                () -> assertTrue(mysqlSql.contains("batch_job_instance")),
                () -> assertTrue(mysqlSql.contains("batch_step_execution")),
                () -> assertTrue(mysqlSql.contains("batch_job_seq")),
                () -> assertTrue(mssqlSql.contains("dbo.batch_job_instance")),
                () -> assertTrue(mssqlSql.contains("batch_job_seq")),
                () -> assertTrue(mssqlSql.contains("batch_step_execution_seq"))
        );
    }

    @Test
    void triggerEventLaunchLedgerMigrationExistsForActiveRelationalLanes() throws IOException {
        String mysqlV2 = normalizedSql(Path.of("src", "main", "resources", "db", "migration", "controlplane", "mysql", "V2__trigger_event_launch_ledger.sql"));
        String mssqlV2 = normalizedSql(Path.of("src", "main", "resources", "db", "migration", "controlplane", "mssql", "V2__trigger_event_launch_ledger.sql"));

        assertAll(
                () -> assertTrue(mysqlV2.contains("add column launch_status varchar(20) not null default 'not_started'")),
                () -> assertTrue(mysqlV2.contains("active_selected_job_key varchar(200) as")),
                () -> assertTrue(mysqlV2.contains("create unique index uk_trigger_event_active_job")),
                () -> assertTrue(mysqlV2.contains("launch_status = 'in_progress'")),
                () -> assertTrue(mssqlV2.contains("active_selected_job_key as")),
                () -> assertTrue(mssqlV2.contains("create unique index uk_trigger_event_active_job")),
                () -> assertTrue(mssqlV2.contains("where launch_status = 'in_progress' and active_run_guard_enabled = 1")),
                () -> assertTrue(mssqlV2.contains("create unique index uk_trigger_event_claim_id on dbo.controlplane_trigger_event (claim_id) where claim_id is not null")),
                () -> assertTrue(mysqlV2.contains("foreign key (duplicate_of_trigger_event_pk) references controlplane_trigger_event (trigger_event_pk) on delete set null")),
                () -> assertTrue(mssqlV2.contains("foreign key (duplicate_of_trigger_event_pk) references dbo.controlplane_trigger_event (trigger_event_pk) on delete set null"))
        );
    }

    private String normalizedSql(Path path) throws IOException {
        return Files.readString(path)
                .replace("\r", " ")
                .replace("\n", " ")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }
}
