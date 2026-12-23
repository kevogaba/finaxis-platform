/**
 * How a call to an external service may fail (ADR 0063, decisions 6-10): the closed set of failure
 * kinds ({@code IntegrationFailureKind}), the exception every outbound adapter raises with one, and
 * the guard that gives each integration its deadline, circuit breaker, concurrency limit and meter
 * ({@code ExternalIntegration}).
 */
@org.springframework.modulith.NamedInterface("integration")
package com.finaxis.platform.common.integration;
