/**
 * Bounded scheduled work, exposed for cross-module reuse: {@code BoundedRotation} takes a run's
 * candidates in turns, so each run is bounded and every candidate is reached over the rotation (ADR
 * 0041).
 */
@org.springframework.modulith.NamedInterface("scheduling")
package com.finaxis.platform.common.scheduling;
