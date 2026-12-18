package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.requireNotPlatformOrganisation
import com.finaxis.platform.lifecycle.domain.BusinessCalendarAuditActions
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.domain.ClosureStatus
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant or branch closure proposal (ADR 0060 Q8, decision B). A null [branchId] is tenant-wide.
 */
data class ProposeClosureCommand(
    val caller: TenantCaller,
    val branchId: UUID?,
    val closureDate: LocalDate,
    val reason: String,
)

/**
 * A decision on one closure. A reject and a cancel require [reason]; the other acts take none.
 */
data class ClosureDecisionCommand(
    val caller: TenantCaller,
    val closureId: UUID,
    val reason: String? = null,
)

/** One page of closures and the total of all matches the caller may see. */
data class ClosurePage(
    val items: List<BusinessCalendarClosure>,
    val totalItems: Long,
)

/**
 * The tenant's and its branches' closures (#507, ADR 0060 Q8, plan decisions B, H, K, L and M): a
 * maker proposes, a second person approves, rejects or cancels, and only the proposer withdraws.
 *
 * The organisation is always the caller's active one, and the `PLATFORM` organisation is refused
 * first. A proposal and each act are checked for their permission before anything else (decision
 * K: a branch closure needs the permission at that branch). A decision names only a closure id, so
 * its target is found through the authorised combined lookup. An unknown id and an invisible row
 * are the same 403; only a tenant-wide holder learns that an id is unknown (404).
 *
 * A closure's date must lie after the tenant's business date at every act that could change a day
 * already reached (decision H): propose, approve and cancel. Approve and cancel lock the business
 * date `FOR SHARE` after the closure row, so the date cannot pass between the check and the commit.
 *
 * Every act writes its audit row and its configuration change rows in the same transaction. A
 * second-person refusal is audited `DENIED` before it is raised (decision M).
 */
@Service
class BusinessCalendarClosureService(
    private val permissionGuard: PermissionGuard,
    private val closures: BusinessCalendarClosureStore,
    private val businessDates: BusinessDateStore,
    private val auditService: AuditService,
    private val audit: BusinessCalendarAudit,
    private val changes: BusinessCalendarChangeRecorder,
) {
    private val decisions =
        ClosureDecisions(
            permissionGuard = permissionGuard,
            closures = closures,
            businessDates = businessDates,
            auditService = auditService,
            audit = audit,
            changes = changes,
        )

    /** Proposes a closure of the branch, or of the whole tenant when the branch is null. */
    @Transactional
    fun propose(command: ProposeClosureCommand): BusinessCalendarClosure {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        auditService.requireNotPlatformOrganisation(
            organisation,
            BusinessCalendarAuditActions.CLOSURE_PROPOSE,
            actor,
        )
        requireProposePermission(command)
        requireTenantBranch(organisation, command.branchId)
        val reasonLength = requireReason(command.reason)
        requireProposableDate(organisation, command.closureDate)
        if (closures.approvedExists(organisation, command.branchId, command.closureDate)) {
            throw ConflictException(
                code = BusinessCalendarErrors.CLOSURE_ALREADY_APPROVED,
                safeDetail = "An approved closure already exists for this scope and date.",
            )
        }
        val closure =
            try {
                closures.insert(
                    NewClosure(
                        organisationId = organisation,
                        branchId = command.branchId,
                        closureDate = command.closureDate,
                        reason = command.reason,
                        proposedBy = actor,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = BusinessCalendarErrors.CLOSURE_PENDING_EXISTS,
                    safeDetail = "A pending closure already exists for this scope and date.",
                    cause = ex,
                )
            }
        audit.closure(
            BusinessCalendarAuditActions.CLOSURE_PROPOSE,
            actor,
            closure,
            ClosureStatus.PENDING,
            reasonLength,
        )
        changes.closureProposed(actor, closure)
        return closure
    }

    /** Approves a PENDING closure proposed by someone else, under `business_calendar.approve`. */
    @Transactional
    fun approve(command: ClosureDecisionCommand): BusinessCalendarClosure =
        decisions.decide(ClosureAct.APPROVE, command)

    /** Rejects a PENDING closure proposed by someone else, with a reason. */
    @Transactional
    fun reject(command: ClosureDecisionCommand): BusinessCalendarClosure =
        decisions.decide(ClosureAct.REJECT, command)

    /** Withdraws a PENDING closure, under `business_calendar.propose`, by its proposer only. */
    @Transactional
    fun withdraw(command: ClosureDecisionCommand): BusinessCalendarClosure =
        decisions.decide(ClosureAct.WITHDRAW, command)

    /** Cancels an APPROVED closure proposed by someone else, before its date, with a reason. */
    @Transactional
    fun cancel(command: ClosureDecisionCommand): BusinessCalendarClosure =
        decisions.decide(ClosureAct.CANCEL, command)

    /**
     * A bounded page of the tenant's closures by date, under `business_calendar.view`. A branch
     * holder sees its branches' closures and every tenant-wide one. A reversed window is refused
     * here as a 400 `invalid_parameter` as well, so a caller that skips the web check still gets a
     * named 400, never a 500.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        filter: ClosureFilter,
        caller: TenantCaller,
    ): ClosurePage {
        val visibility = requireView(caller)
        requireValidPage(filter.page, filter.size)
        if (filter.from != null && filter.to != null && filter.to.isBefore(filter.from)) {
            throw InvalidRequestException(
                code = "invalid_parameter",
                safeDetail = "The to parameter must fall on or after the from parameter.",
            )
        }
        val scoped =
            filter.copy(
                organisationId = caller.activeOrganisationId,
                visibleBranchIds = visibility.requireListRestriction(),
            )
        return ClosurePage(items = closures.search(scoped), totalItems = closures.count(scoped))
    }

    /** One closure of any status, under `business_calendar.view`, by the same visibility. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        closureId: UUID,
        caller: TenantCaller,
    ): BusinessCalendarClosure {
        val visibility = requireView(caller)
        val closure = closures.findById(caller.activeOrganisationId, closureId)
        if (closure == null || closure.branchId?.let(visibility::canSee) == false) {
            throw unseen(visibility)
        }
        return closure
    }

    /** Refuses a caller who holds the view nowhere in the tenant, naming it (ADR 0030). */
    private fun requireView(caller: TenantCaller): BranchVisibility {
        val visibility =
            permissionGuard.branchVisibility(
                caller.actorId,
                caller.activeOrganisationId,
                BusinessCalendarPermissions.VIEW,
            )
        if (visibility is BranchVisibility.Branches && visibility.branchIds.isEmpty()) {
            throw MissingPermissionException(BusinessCalendarPermissions.VIEW)
        }
        return visibility
    }

    /**
     * Requires [branchId], when given, to be a branch of [organisation]: another tenant's branch
     * or an unknown id is not found, rather than a 500 on the foreign key.
     */
    private fun requireTenantBranch(
        organisation: UUID,
        branchId: UUID?,
    ) {
        if (branchId != null && !closures.branchExists(organisation, branchId)) {
            throw ResourceNotFoundException()
        }
    }

    /** Requires [date] after the organisation's business date, read plainly (decision H). */
    private fun requireProposableDate(
        organisation: UUID,
        date: LocalDate,
    ) {
        requireWithinCalendarRange(date)
        val current = businessDates.current(organisation) ?: throw businessDateMissing()
        if (!date.isAfter(current.currentBusinessDate)) throw notFuture()
    }

    /** Checks a proposal's permission: its branch's, or the tenant's when tenant-wide. */
    private fun requireProposePermission(command: ProposeClosureCommand) {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        val branch = command.branchId
        if (branch == null) {
            permissionGuard.requireTenantPermission(
                actor,
                organisation,
                BusinessCalendarPermissions.PROPOSE,
            )
        } else {
            permissionGuard.requireBranchPermission(
                actor,
                organisation,
                branch,
                BusinessCalendarPermissions.PROPOSE,
            )
        }
    }
}

/** The four acts on a closure after its proposal, with the rules each one is checked by. */
private enum class ClosureAct(
    val action: String,
    val permission: String,
    val from: ClosureStatus,
    val needsReason: Boolean,
    val needsFutureDate: Boolean,
) {
    APPROVE(
        BusinessCalendarAuditActions.CLOSURE_APPROVE,
        BusinessCalendarPermissions.APPROVE,
        ClosureStatus.PENDING,
        needsReason = false,
        needsFutureDate = true,
    ),
    REJECT(
        BusinessCalendarAuditActions.CLOSURE_REJECT,
        BusinessCalendarPermissions.APPROVE,
        ClosureStatus.PENDING,
        needsReason = true,
        needsFutureDate = false,
    ),
    WITHDRAW(
        BusinessCalendarAuditActions.CLOSURE_WITHDRAW,
        BusinessCalendarPermissions.PROPOSE,
        ClosureStatus.PENDING,
        needsReason = false,
        needsFutureDate = false,
    ),
    CANCEL(
        BusinessCalendarAuditActions.CLOSURE_CANCEL,
        BusinessCalendarPermissions.APPROVE,
        ClosureStatus.APPROVED,
        needsReason = true,
        needsFutureDate = true,
    ),
}

/**
 * The four decisions on one closure (decisions B, H, K and M), in the order the plan fixes: the
 * authorised lookup, the status, the second-person rule, the reason, the business-date guard and
 * the guarded write. Kept apart from [BusinessCalendarClosureService] so that each class stays
 * within Detekt's limits.
 */
private class ClosureDecisions(
    private val permissionGuard: PermissionGuard,
    private val closures: BusinessCalendarClosureStore,
    private val businessDates: BusinessDateStore,
    private val auditService: AuditService,
    private val audit: BusinessCalendarAudit,
    private val changes: BusinessCalendarChangeRecorder,
) {
    fun decide(
        act: ClosureAct,
        command: ClosureDecisionCommand,
    ): BusinessCalendarClosure {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        auditService.requireNotPlatformOrganisation(organisation, act.action, actor)
        val before = lockDecidable(act, command)
        if (before.status != act.from) throw notInStatus(act)
        requireSecondPerson(act, before, actor)
        val reasonLength = if (act.needsReason) requireReason(command.reason) else null
        if (act.needsFutureDate) requireAfterBusinessDate(organisation, before.closureDate)
        val after = write(act, before, actor, command.reason) ?: throw notInStatus(act)
        audit.closure(act.action, actor, after, after.status, reasonLength)
        changes.closureStatusChanged(
            actorId = actor,
            from = before.status,
            closure = after,
            approvedBy = if (act == ClosureAct.APPROVE) actor else null,
        )
        return after
    }

    /**
     * Locks the closure through the authorised combined lookup (decision K). An unknown id is a 404
     * only for a tenant-wide holder; a row the caller may not decide is the same 403 as an unknown
     * id for anyone else, so existence is no oracle. A tenant-wide closure is decided only by a
     * holder of the tenant (`AllBranches`), a branch closure by a holder of that branch.
     */
    private fun lockDecidable(
        act: ClosureAct,
        command: ClosureDecisionCommand,
    ): BusinessCalendarClosure {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        val visibility =
            permissionGuard.mutationBranchVisibility(actor, organisation, act.permission)
        requireVisibleMutation(act, visibility, actor, organisation)
        val closure =
            closures.lockById(organisation, command.closureId) ?: throw unseen(visibility)
        val decidable =
            closure.branchId?.let(visibility::canSee)
                ?: (visibility == BranchVisibility.AllBranches)
        if (!decidable) throw ForbiddenOperationException()
        return closure
    }

    /**
     * An empty [visibility] means no branch passes the mutation and its view together. That is a
     * named 403 before any lookup (ADR 0030, decision 4): the mutation when the caller holds it
     * nowhere, otherwise the view it lacks. A caller holding the mutation tenant-wide is never
     * refused here, so the lookup and the unseen-closure rule below still apply to it.
     */
    private fun requireVisibleMutation(
        act: ClosureAct,
        visibility: BranchVisibility,
        actor: UUID,
        organisation: UUID,
    ) {
        if (visibility !is BranchVisibility.Branches || visibility.branchIds.isNotEmpty()) return
        val held = permissionGuard.branchVisibility(actor, organisation, act.permission)
        val heldNowhere = held is BranchVisibility.Branches && held.branchIds.isEmpty()
        throw MissingPermissionException(
            if (heldNowhere) act.permission else BusinessCalendarPermissions.VIEW,
        )
    }

    /** Refuses a proposer's own approve, reject or cancel, and a withdraw by anyone else. */
    private fun requireSecondPerson(
        act: ClosureAct,
        closure: BusinessCalendarClosure,
        actor: UUID,
    ) {
        if (act == ClosureAct.WITHDRAW) {
            if (closure.proposedBy != actor) {
                refuse(
                    act,
                    closure,
                    actor,
                    ForbiddenOperationException(
                        code = BusinessCalendarErrors.CLOSURE_NOT_PROPOSER,
                        safeDetail = "Only the proposer may withdraw this closure.",
                    ),
                )
            }
        } else if (closure.proposedBy == actor) {
            refuse(
                act,
                closure,
                actor,
                ForbiddenOperationException(
                    code = BusinessCalendarErrors.CLOSURE_SELF_DECISION,
                    safeDetail = "The proposer may not decide this closure.",
                ),
            )
        }
    }

    /** Audits the refusal as `DENIED` (decision M) and then raises it. */
    private fun refuse(
        act: ClosureAct,
        closure: BusinessCalendarClosure,
        actor: UUID,
        refusal: ForbiddenOperationException,
    ): Nothing {
        audit.closureRefused(act.action, actor, closure, refusal.code)
        throw refusal
    }

    /**
     * Locks the business date `FOR SHARE` and requires [date] after it (decision H), so an
     * approval or a cancellation never changes a day already reached.
     */
    private fun requireAfterBusinessDate(
        organisation: UUID,
        date: LocalDate,
    ) {
        val current =
            businessDates.lockCurrentForPosting(organisation) ?: throw businessDateMissing()
        if (!date.isAfter(current.currentBusinessDate)) throw notFuture()
    }

    /** The guarded write: null when the row is no longer in the status the act leaves from. */
    private fun write(
        act: ClosureAct,
        closure: BusinessCalendarClosure,
        actor: UUID,
        reason: String?,
    ): BusinessCalendarClosure? =
        when (act) {
            ClosureAct.APPROVE -> {
                approveGuarded(closure, actor)
            }

            ClosureAct.REJECT -> {
                closures.decide(closure, ClosureStatus.REJECTED, actor, requireNotNull(reason))
            }

            ClosureAct.WITHDRAW -> {
                closures.decide(closure, ClosureStatus.WITHDRAWN, actor, null)
            }

            ClosureAct.CANCEL -> {
                closures.cancel(closure, actor, requireNotNull(reason))
            }
        }

    /** An approval whose scope already holds an approved closure for the date is a conflict. */
    private fun approveGuarded(
        closure: BusinessCalendarClosure,
        actor: UUID,
    ): BusinessCalendarClosure? =
        try {
            closures.decide(closure, ClosureStatus.APPROVED, actor, null)
        } catch (ex: DuplicateKeyException) {
            throw ConflictException(
                code = BusinessCalendarErrors.CLOSURE_ALREADY_APPROVED,
                safeDetail = "An approved closure already exists for this scope and date.",
                cause = ex,
            )
        }

    private fun notInStatus(act: ClosureAct): ApplicationException =
        if (act.from == ClosureStatus.PENDING) {
            ConflictException(
                code = BusinessCalendarErrors.CLOSURE_NOT_PENDING,
                safeDetail = "The closure is not pending.",
            )
        } else {
            ConflictException(
                code = BusinessCalendarErrors.CLOSURE_NOT_APPROVED,
                safeDetail = "The closure is not approved.",
            )
        }
}

/** A closure a caller may not see is a 403 for everyone but a tenant-wide holder (404). */
private fun unseen(visibility: BranchVisibility): ApplicationException =
    if (visibility == BranchVisibility.AllBranches) {
        ResourceNotFoundException()
    } else {
        ForbiddenOperationException()
    }

/** Refuses a reason that is blank or over 500 code points; returns its length in code points. */
private fun requireReason(reason: String?): Int {
    if (reason.isNullOrBlank()) {
        throw InvalidOperationException(
            code = BusinessCalendarErrors.REASON_REQUIRED,
            safeDetail = "A reason is required.",
        )
    }
    val length = reason.codePointCount(0, reason.length)
    if (length > MAX_CALENDAR_REASON_LENGTH) {
        throw InvalidOperationException(
            code = BusinessCalendarErrors.REASON_TOO_LONG,
            safeDetail = "The reason is longer than 500 characters.",
        )
    }
    return length
}

private fun businessDateMissing(): ApplicationException =
    ConflictException(
        code = BusinessCalendarErrors.BUSINESS_DATE_MISSING,
        safeDetail = "The organisation has no business date.",
    )

private fun notFuture(): ApplicationException =
    InvalidOperationException(
        code = BusinessCalendarErrors.CLOSURE_DATE_NOT_FUTURE,
        safeDetail = "The closure must fall after the business date.",
    )

/** The most code points a closure's reason may hold (decision B). */
private const val MAX_CALENDAR_REASON_LENGTH = 500
