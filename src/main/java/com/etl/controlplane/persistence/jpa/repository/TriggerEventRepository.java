package com.etl.controlplane.persistence.jpa.repository;

import com.etl.controlplane.persistence.jpa.entity.TriggerEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface TriggerEventRepository extends JpaRepository<TriggerEvent, Long> {

	Optional<TriggerEvent> findByTriggerEventId(String triggerEventId);

	Optional<TriggerEvent> findFirstByJobKeyIgnoreCaseAndLaunchStatusAndActiveRunGuardEnabled(
			String jobKey, String launchStatus, Boolean activeRunGuardEnabled);

	List<TriggerEvent> findByJobKeyOrderByTriggerEventPkDesc(String jobKey);

	long countByJobKey(String jobKey);

	List<TriggerEvent> findBySchedulePkOrderByTriggerEventPkDesc(Long schedulePk);

	long countBySchedulePk(Long schedulePk);

	@Modifying
	@Transactional
	@Query("""
			update TriggerEvent e
			set e.launchStatus = 'IN_PROGRESS', e.claimId = :claimId,
			    e.activeRunGuardEnabled = :enforceActiveRun, e.launchStartedAt = :startedAt,
			    e.launchCompletedAt = null, e.workerPid = null, e.workerExitCode = null,
			    e.launchMessage = null, e.updatedAt = :startedAt, e.updatedBy = :updatedBy
			where e.triggerEventId = :triggerEventId and e.jobKey = :jobKey
			  and e.launchStatus = 'NOT_STARTED'
			""")
	int acquireLaunch(@Param("triggerEventId") String triggerEventId,
	                  @Param("jobKey") String jobKey,
	                  @Param("claimId") String claimId,
	                  @Param("enforceActiveRun") Boolean enforceActiveRun,
	                  @Param("startedAt") java.time.LocalDateTime startedAt,
	                  @Param("updatedBy") String updatedBy);

	@Modifying
	@Transactional
	@Query("""
			update TriggerEvent e
			set e.launchStatus = 'BLOCKED', e.decisionStatus = :decisionStatus,
			    e.launchCompletedAt = :attemptedAt, e.launchMessage = :message,
			    e.activeRunGuardEnabled = false,
			    e.updatedAt = :attemptedAt, e.updatedBy = :updatedBy
			where e.triggerEventId = :triggerEventId and e.jobKey = :jobKey
			  and e.launchStatus in ('NOT_STARTED', 'IN_PROGRESS')
			""")
	int blockLaunch(@Param("triggerEventId") String triggerEventId,
	                @Param("jobKey") String jobKey,
	                @Param("decisionStatus") String decisionStatus,
	                @Param("attemptedAt") java.time.LocalDateTime attemptedAt,
	                @Param("message") String message,
	                @Param("updatedBy") String updatedBy);

	@Modifying
	@Transactional
	@Query("""
			update TriggerEvent e
			set e.workerPid = :workerPid, e.updatedAt = :updatedAt, e.updatedBy = :updatedBy
			where e.triggerEventId = :triggerEventId and e.claimId = :claimId
			  and e.launchStatus = 'IN_PROGRESS'
			""")
	int updateWorkerPid(@Param("triggerEventId") String triggerEventId,
	                    @Param("claimId") String claimId,
	                    @Param("workerPid") Long workerPid,
	                    @Param("updatedAt") java.time.LocalDateTime updatedAt,
	                    @Param("updatedBy") String updatedBy);

	@Modifying
	@Transactional
	@Query("""
			update TriggerEvent e
			set e.launchStatus = :status, e.launchCompletedAt = :completedAt,
			    e.workerExitCode = :workerExitCode, e.launchMessage = :message,
			    e.updatedAt = :completedAt, e.updatedBy = :updatedBy
			where e.triggerEventId = :triggerEventId and e.claimId = :claimId
			  and e.launchStatus = 'IN_PROGRESS'
			""")
	int finishLaunch(@Param("triggerEventId") String triggerEventId,
	                 @Param("claimId") String claimId,
	                 @Param("status") String status,
	                 @Param("completedAt") java.time.LocalDateTime completedAt,
	                 @Param("workerExitCode") Integer workerExitCode,
	                 @Param("message") String message,
	                 @Param("updatedBy") String updatedBy);
}


