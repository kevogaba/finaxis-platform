package com.finaxis.platform.lifecycle.application.dayend

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.BusinessDateSnapshot
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.LifecycleErrorCodes
import com.finaxis.platform.lifecycle.domain.EndOfDayAuditActions
import com.finaxis.platform.lifecycle.domain.EndOfDayOverrideStatus
import com.finaxis.platform.lifecycle.domain.EndOfDayPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Lets an unsettled business day end (#582, ADR 0067 M14): whoever may start close of business asks
 * and says why, a holder of `business_date.override` authorises, and the day then ends under it
 * ([EndOfDayGate]). It covers that day and the checks that failed when it was asked, nothing else.
 *
 * Asking and authorising take the business-date row first and the override after it, in the order
 * in which ending the day takes them.
 */
@Service
class EndOfDayOverrideService(
    private val permissionGuard: PermissionGuard,
    private val businessDates: BusinessDateStore,
    private val gate: EndOfDayGate,
    private val overrides: EndOfDayOverrideStore,
    private val secondPerson: EndOfDaySecondPerson,
    private val record: EndOfDayRecorder,
) {
    /**
     * Asks to end the current day although the checks that fail now fail. [nextDate] is the date
     * the day is to move to, the next one unless stated: whether its books are open is a check.
     */
    @Transactional
    fun request(
        caller: TenantCaller,
        reason: String,
        nextDate: LocalDate? = null,
    ): EndOfDayOverride {
        require(caller, EndOfDayPermissions.REQUEST)
        requireReason(reason)
        val current = openDay(caller)
        val moveTo = nextDate ?: current.currentBusinessDate.plusDays(1)
        requireLater(moveTo, current)
        val failing = gate.readiness(caller.activeOrganisationId, current, moveTo).failedCodes
        if (failing.isEmpty()) {
            conflict(
                LifecycleErrorCodes.END_OF_DAY_NOTHING_TO_OVERRIDE,
                "No check fails, so the day may end.",
            )
        }
        requireNotCovered(caller, current, failing)
        val created = insert(caller, current, failing, reason)
        record.act(EndOfDayAuditActions.REQUEST, caller.actorId, created)
        return created
    }

    /** A second override is for what an authorised one of the day leaves out. */
    private fun requireNotCovered(
        caller: TenantCaller,
        current: BusinessDateSnapshot,
        failing: List<String>,
    ) {
        val authorised =
            overrides.lockAuthorised(caller.activeOrganisationId, current.currentBusinessDate)
        if (authorised.any { it.covers(failing) }) {
            conflict(
                LifecycleErrorCodes.END_OF_DAY_OVERRIDE_OPEN,
                "An authorised override of this day already covers what fails.",
            )
        }
    }

    private fun insert(
        caller: TenantCaller,
        current: BusinessDateSnapshot,
        failing: List<String>,
        reason: String,
    ): EndOfDayOverride =
        try {
            overrides.insert(
                NewEndOfDayOverride(
                    organisationId = caller.activeOrganisationId,
                    businessDate = current.currentBusinessDate,
                    failedChecks = failing,
                    reason = reason,
                    proposedBy = caller.actorId,
                ),
            )
        } catch (ex: DuplicateKeyException) {
            throw ConflictException(
                code = LifecycleErrorCodes.END_OF_DAY_OVERRIDE_OPEN,
                safeDetail = "An override of this day already waits.",
                cause = ex,
            )
        }

    /**
     * Authorises a pending override of the day that is still open. The person who asked may only
     * while the tenant has switched the second person off (ADR 0066), which the row then says.
     */
    @Transactional
    fun approve(
        caller: TenantCaller,
        overrideId: UUID,
    ): EndOfDayOverride {
        val action = EndOfDayAuditActions.APPROVE
        require(caller, EndOfDayPermissions.OVERRIDE)
        val current = lockedDay(caller)
        val pending = pending(caller, overrideId)
        if (current.status != OPEN || current.currentBusinessDate != pending.businessDate) {
            conflict(
                LifecycleErrorCodes.END_OF_DAY_OVERRIDE_STALE,
                "The day this was asked for is no longer the open business date.",
            )
        }
        if (pending.proposedBy == caller.actorId &&
            secondPerson.required(caller.activeOrganisationId)
        ) {
            refuseOwn(action, caller, pending)
        }
        val approved =
            overrides.decide(pending, EndOfDayOverrideStatus.APPROVED, caller.actorId, null)
        record.approved(caller.actorId, approved)
        return approved
    }

    /** Refuses a pending override that somebody else asked for. */
    @Transactional
    fun reject(
        caller: TenantCaller,
        overrideId: UUID,
        reason: String,
    ): EndOfDayOverride {
        val action = EndOfDayAuditActions.REJECT
        require(caller, EndOfDayPermissions.OVERRIDE)
        requireReason(reason)
        val pending = pending(caller, overrideId)
        if (pending.proposedBy == caller.actorId) refuseOwn(action, caller, pending)
        val rejected =
            overrides.decide(pending, EndOfDayOverrideStatus.REJECTED, caller.actorId, reason)
        record.act(action, caller.actorId, rejected)
        return rejected
    }

    /** Takes back one's own pending override. */
    @Transactional
    fun withdraw(
        caller: TenantCaller,
        overrideId: UUID,
    ): EndOfDayOverride {
        val action = EndOfDayAuditActions.WITHDRAW
        require(caller, EndOfDayPermissions.REQUEST)
        val pending = pending(caller, overrideId)
        if (pending.proposedBy != caller.actorId) {
            refuse(
                action,
                caller,
                pending,
                LifecycleErrorCodes.END_OF_DAY_OVERRIDE_NOT_REQUESTER,
                "Only the person who asked may withdraw it.",
            )
        }
        val withdrawn =
            overrides.decide(pending, EndOfDayOverrideStatus.WITHDRAWN, caller.actorId, null)
        record.act(action, caller.actorId, withdrawn)
        return withdrawn
    }

    /** A page of the tenant's overrides, newest day first, under `business_date.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        caller: TenantCaller,
        status: EndOfDayOverrideStatus?,
        page: Int,
        size: Int,
    ): EndOfDayOverridePage {
        require(caller, EndOfDayPermissions.VIEW)
        requireValidPage(page, size)
        return overrides.list(caller.activeOrganisationId, status, page, size)
    }

    /** One override of the tenant, under `business_date.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        caller: TenantCaller,
        overrideId: UUID,
    ): EndOfDayOverride {
        require(caller, EndOfDayPermissions.VIEW)
        return overrides.findById(caller.activeOrganisationId, overrideId)
            ?: throw ResourceNotFoundException()
    }

    private fun require(
        caller: TenantCaller,
        permission: String,
    ) = permissionGuard.requireTenantPermission(
        caller.actorId,
        caller.activeOrganisationId,
        permission,
    )

    private fun openDay(caller: TenantCaller): BusinessDateSnapshot =
        lockedDay(caller).also {
            if (it.status != OPEN) {
                conflict(
                    LifecycleErrorCodes.END_OF_DAY_OVERRIDE_STALE,
                    "The business date is not open.",
                )
            }
        }

    private fun lockedDay(caller: TenantCaller): BusinessDateSnapshot =
        businessDates.lockCurrentForPosting(caller.activeOrganisationId)
            ?: throw ResourceNotFoundException()

    private fun pending(
        caller: TenantCaller,
        overrideId: UUID,
    ): EndOfDayOverride {
        val found =
            overrides.lockById(caller.activeOrganisationId, overrideId)
                ?: throw ResourceNotFoundException()
        if (found.status != EndOfDayOverrideStatus.PENDING) {
            conflict(
                LifecycleErrorCodes.END_OF_DAY_OVERRIDE_NOT_PENDING,
                "The override is not pending.",
            )
        }
        return found
    }

    private fun refuseOwn(
        action: String,
        caller: TenantCaller,
        pending: EndOfDayOverride,
    ): Nothing =
        refuse(
            action,
            caller,
            pending,
            LifecycleErrorCodes.END_OF_DAY_OVERRIDE_SELF_DECISION,
            "The person who asked may not decide it.",
        )

    private fun refuse(
        action: String,
        caller: TenantCaller,
        pending: EndOfDayOverride,
        code: String,
        detail: String,
    ): Nothing {
        record.refused(action, caller.actorId, pending, code)
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun requireLater(
        moveTo: LocalDate,
        current: BusinessDateSnapshot,
    ) {
        if (!moveTo.isAfter(current.currentBusinessDate)) {
            throw InvalidOperationException(
                safeDetail = "The new business date must be after the current one.",
            )
        }
    }

    private fun requireReason(reason: String) {
        val length = reason.codePointCount(0, reason.length)
        if (reason.isBlank() || length > MAXIMUM_REASON_LENGTH) {
            throw InvalidOperationException(
                safeDetail = "A reason of 1 to 500 characters is required.",
            )
        }
    }

    private fun conflict(
        code: String,
        detail: String,
    ): Nothing = throw ConflictException(code = code, safeDetail = detail)

    private companion object {
        const val OPEN = "OPEN"
        const val MAXIMUM_REASON_LENGTH = 500
    }
}
