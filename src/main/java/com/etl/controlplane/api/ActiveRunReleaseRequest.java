package com.etl.controlplane.api;

/**
 * Explicit operator confirmation before releasing an unresolved selected-job launch claim.
 */
public record ActiveRunReleaseRequest(String requestedBy, String reason, boolean workerStopped) {
}
