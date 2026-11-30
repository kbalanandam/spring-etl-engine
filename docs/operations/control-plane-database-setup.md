# Control-plane relational bring-up (quick runbook)

## Purpose

Provide a short operational sequence for bringing up the optional control-plane runtime against supported relational engines while keeping direct selected-job ETL execution unchanged.

## Preconditions

- Database server is reachable.
- Driver and connection settings are provided through environment variables.
- You are running from repository root.

## MySQL lane (example)

```powershell
$env:CONTROLPLANE_DB_VENDOR="mysql"
$env:CONTROLPLANE_DB_URL="jdbc:mysql://localhost:3306/etl_controlplane?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
$env:CONTROLPLANE_DB_USERNAME="root"
$env:CONTROLPLANE_DB_PASSWORD="<password>"
$env:CONTROLPLANE_DB_DRIVER_CLASS_NAME="com.mysql.cj.jdbc.Driver"
powershell.exe -ExecutionPolicy Bypass -File .\scripts\setup-controlplane.ps1 -Vendor mysql -ServerName localhost -Port 3306 -DatabaseName etl_controlplane -Username root -Password "<password>"
powershell.exe -ExecutionPolicy Bypass -File .\scripts\restart-controlplane.ps1 -Action Start -Profile controlplane -Port 8081 -CleanMode Preserve -StartupTimeoutSec 120
```

## SQL Server lane (example)

```powershell
$env:CONTROLPLANE_DB_VENDOR="mssql"
$env:CONTROLPLANE_DB_URL="jdbc:sqlserver://localhost:1433;databaseName=etl_controlplane;encrypt=true;trustServerCertificate=true"
$env:CONTROLPLANE_DB_USERNAME="sa"
$env:CONTROLPLANE_DB_PASSWORD="<password>"
$env:CONTROLPLANE_DB_DRIVER_CLASS_NAME="com.microsoft.sqlserver.jdbc.SQLServerDriver"
powershell.exe -ExecutionPolicy Bypass -File .\scripts\setup-controlplane.ps1 -Vendor mssql -ServerName localhost -Port 1433 -DatabaseName etl_controlplane -Username sa -Password "<password>"
powershell.exe -ExecutionPolicy Bypass -File .\scripts\restart-controlplane.ps1 -Action Start -Profile controlplane -Port 8081 -CleanMode Preserve -StartupTimeoutSec 120
```

## Quick checks

- Check startup logs for profile + datasource readiness in `logs/startup/startup.log`.
- Check API health and active database metadata through `GET /api/v1/system/info`.
- Confirm direct selected-job ETL execution remains independent of control-plane by running a selected `etl.config.job` flow.

## Resetting a disposable development database for the squashed V2 migration

The launch lifecycle columns and selected-job active-run constraint now ship together in V2. The earlier development version of V2 created `controlplane_job_launch_guard`; that migration has been replaced, and there is no V3 data-transfer migration. Existing databases with the old V2 history will fail Flyway validation against the new V2 checksum.

For development databases whose contents are disposable, recreate the selected control-plane database (or its dedicated schema) before restarting the application. This permanently deletes all data in that database, including trigger history and Spring Batch metadata. Confirm the database name and take any needed backup first. Then rerun the matching `setup-controlplane.ps1` command above and restart; Flyway will build the schema from the current V1/V1.1/V2 migrations. Do not run `repair` to bypass the checksum mismatch: repair does not execute the edited V2 SQL. For any database whose contents must be retained, do not reset it; the squashed migration history is intended for fresh development databases and requires a separately planned forward migration for retained installations.

## Related references

- `docs/config/control-plane/control-plane-persistence-profiles.md`
- `scripts/setup-controlplane.ps1`
- `scripts/restart-controlplane.ps1`
