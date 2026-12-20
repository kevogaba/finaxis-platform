package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * The permission, clock and refusal controls of the pack-change acts (#512, decision L; the
 * pattern of `PackVersionControls`). The permission check goes first and needs no lookup, so an
 * unknown id answers the named 403 to a caller without the code. [refuse] records a `DENIED` row
 * through [RegulatoryBindingAudit] before it throws, so every identity refusal leaves a trace.
 */
@Component
class RegulatoryBindingControls(
    private val permissions: RegulatoryPermissionGuard,
    private val audit: RegulatoryBindingAudit,
    private val clock: Clock,
) {
    /** Requires [actorId] to hold [code] in the platform organisation, and its views (ADR 0030). */
    fun requirePermission(
        actorId: UUID,
        code: String,
    ) {
        permissions.requirePlatformPermission(actorId, code)
    }

    /** The instant an act is recorded at, read from the application clock. */
    fun now(): Instant = Instant.now(clock)

    /**
     * Records [failure] as a `DENIED` row of [act] by [actorId] under [organisationId] through the
     * independent audit write, then throws it. [bindingId] names the binding, when there is one.
     */
    fun refuse(
        act: RegulatoryBindingAct,
        actorId: UUID,
        organisationId: UUID,
        failure: ApplicationException,
        bindingId: UUID? = null,
    ): Nothing {
        audit.refused(act, actorId, organisationId, failure.code, bindingId)
        throw failure
    }
}
