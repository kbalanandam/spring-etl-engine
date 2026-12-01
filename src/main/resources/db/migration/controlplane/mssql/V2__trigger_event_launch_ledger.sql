ALTER TABLE dbo.controlplane_trigger_event
    ADD launch_status VARCHAR(20) NOT NULL CONSTRAINT df_trigger_event_launch_status DEFAULT 'NOT_STARTED',
        claim_id VARCHAR(80) NULL,
        active_run_guard_enabled BIT NOT NULL CONSTRAINT df_trigger_event_active_guard DEFAULT 0,
        worker_pid BIGINT NULL,
        launch_started_at DATETIME2 NULL,
        launch_completed_at DATETIME2 NULL,
        worker_exit_code INT NULL,
        launch_message VARCHAR(2000) NULL,
        duplicate_of_trigger_event_pk BIGINT NULL,
        duplicate_of_trigger_event_id VARCHAR(80) NULL,
        active_selected_job_key AS (
            CASE
                WHEN launch_status = 'IN_PROGRESS' AND active_run_guard_enabled = 1 THEN job_key
                ELSE NULL
            END
        ) PERSISTED;

ALTER TABLE dbo.controlplane_trigger_event
    ADD CONSTRAINT chk_trigger_event_launch_status
        CHECK (launch_status IN ('NOT_STARTED', 'IN_PROGRESS', 'SUCCEEDED', 'BLOCKED', 'FAILED', 'ABORTED'));
ALTER TABLE dbo.controlplane_trigger_event
    ADD CONSTRAINT fk_trigger_event_duplicate_of
        FOREIGN KEY (duplicate_of_trigger_event_pk)
        REFERENCES dbo.controlplane_trigger_event (trigger_event_pk)
        ON DELETE SET NULL;

CREATE UNIQUE INDEX uk_trigger_event_claim_id ON dbo.controlplane_trigger_event (claim_id)
    WHERE claim_id IS NOT NULL;
CREATE UNIQUE INDEX uk_trigger_event_active_job ON dbo.controlplane_trigger_event (active_selected_job_key)
    WHERE launch_status = 'IN_PROGRESS' AND active_run_guard_enabled = 1;
CREATE INDEX idx_trigger_event_job_launch_time ON dbo.controlplane_trigger_event (job_key, launch_started_at);
