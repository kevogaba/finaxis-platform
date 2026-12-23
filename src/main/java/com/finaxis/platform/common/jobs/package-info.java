/**
 * Shared JobRunr job-execution helpers, exposed for cross-module reuse: per-job step idempotency
 * across retries, the requeue port for a FAILED job ({@code FailedJobRequeuer}) with its JobRunr
 * adapter, the deterministic job id of a dispatch key ({@code deterministicJobId}), and the
 * supervisor that starts a JobRunr worker again after it stopped itself ({@code
 * JobRunrWorkerSupervisor}).
 */
@org.springframework.modulith.NamedInterface("jobs")
package com.finaxis.platform.common.jobs;
