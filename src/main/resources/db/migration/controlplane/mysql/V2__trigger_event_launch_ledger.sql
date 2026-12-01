ALTER TABLE controlplane_trigger_event
    ADD COLUMN launch_status VARCHAR(20) NOT NULL DEFAULT 'NOT_STARTED';
ALTER TABLE controlplane_trigger_event ADD COLUMN claim_id VARCHAR(80) NULL;
ALTER TABLE controlplane_trigger_event
    ADD COLUMN active_run_guard_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE controlplane_trigger_event ADD COLUMN worker_pid BIGINT NULL;
ALTER TABLE controlplane_trigger_event ADD COLUMN launch_started_at TIMESTAMP NULL;
ALTER TABLE controlplane_trigger_event ADD COLUMN launch_completed_at TIMESTAMP NULL;
ALTER TABLE controlplane_trigger_event ADD COLUMN worker_exit_code INT NULL;
ALTER TABLE controlplane_trigger_event ADD COLUMN launch_message VARCHAR(2000) NULL;
ALTER TABLE controlplane_trigger_event ADD COLUMN duplicate_of_trigger_event_pk BIGINT NULL;
ALTER TABLE controlplane_trigger_event ADD COLUMN duplicate_of_trigger_event_id VARCHAR(80) NULL;
ALTER TABLE controlplane_trigger_event
    ADD COLUMN active_selected_job_key VARCHAR(200) AS (
        CASE
            WHEN launch_status = 'IN_PROGRESS' AND active_run_guard_enabled = TRUE THEN job_key
            ELSE NULL
        END
    );

ALTER TABLE controlplane_trigger_event
    ADD CONSTRAINT chk_trigger_event_launch_status
        CHECK (launch_status IN ('NOT_STARTED', 'IN_PROGRESS', 'SUCCEEDED', 'BLOCKED', 'FAILED', 'ABORTED'));
ALTER TABLE controlplane_trigger_event
    ADD CONSTRAINT fk_trigger_event_duplicate_of
        FOREIGN KEY (duplicate_of_trigger_event_pk)
        REFERENCES controlplane_trigger_event (trigger_event_pk)
        ON DELETE SET NULL;

CREATE UNIQUE INDEX uk_trigger_event_claim_id ON controlplane_trigger_event (claim_id);
CREATE UNIQUE INDEX uk_trigger_event_active_job ON controlplane_trigger_event (active_selected_job_key);
CREATE INDEX idx_trigger_event_job_launch_time ON controlplane_trigger_event (job_key, launch_started_at);
