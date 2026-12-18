package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.iam.domain.AuthorityLimitPermissions
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.TenantCaller
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A proposal of one authority limit (#508, ADR 0060 K and L). The caller is the proposer and the
 * organisation is the caller's active one.
 *
 * [subjectType] names the role or the user; [roleId] or [userId] is the id that type requires and
 * the other is null. [maxAmount] is the functional amount, at most six decimals. [effectiveTo] is
 * optional.
 */
data class ProposeAuthorityLimitCommand(
    val caller: TenantCaller,
    val subjectType: AuthoritySubjectType,
    val roleId: UUID?,
    val userId: UUID?,
    val operationClass: AuthorityOperationClass,
    val currencyCode: String,
    val maxAmount: BigDecimal,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
)

/** A decision on one limit: its id, and the reason of a rejection (null for every other act). */
data class AuthorityLimitDecisionCommand(
    val caller: TenantCaller,
    val limitId: UUID,
    val reason: String? = null,
)

/** One page of limits and the total of all matches. */
data class AuthorityLimitPage(
    val items: List<AuthorityLimit>,
    val totalItems: Long,
)

/**
 * The tenant's authority limits (#508, ADR 0060 D10, K, L, M, O and P): a proposer proposes and
 * may withdraw, and a second person approves or rejects (Task 7).
 *
 * A proposal and each act are checked for their permission before anything else, and an act on
 * the `PLATFORM` organisation is refused first. Proposal validation lives in
 * [AuthorityLimitChecks], shared with the decisions. Every act writes its audit row and its
 * configuration change rows in the same transaction, and a refusal that concerns a second person
 * or a self-grant is recorded `DENIED` before it is raised.
 *
 * Reads are gated by `authority_limit.view`, tenant-wide, since limits carry no branch.
 */
@Service
class AuthorityLimitService(
    private val permissionGuard: PermissionGuard,
    private val store: AuthorityLimitStore,
    private val listing: AuthorityLimitListing,
    private val checks: AuthorityLimitChecks,
    private val audit: AuthorityLimitAudit,
    private val changes: AuthorityLimitChangeRecorder,
) {
    private val decisions =
        AuthorityLimitDecisions(permissionGuard, store, checks, audit, changes)

    /** Proposes a limit, which waits as `PENDING` for a second person to decide it. */
    @Transactional
    fun propose(command: ProposeAuthorityLimitCommand): AuthorityLimit {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        checks.requireTenantOrganisation(AuthorityLimitAct.PROPOSE, organisation, actor, null)
        permissionGuard.requireTenantPermission(
            actor,
            organisation,
            AuthorityLimitPermissions.PROPOSE,
        )
        requireLimitDatesWithinCalendar(command.effectiveFrom, command.effectiveTo)
        val subject = checks.requireProposalSubject(organisation, actor, command).id
        checks.requireFunctionalCurrency(organisation, command.currencyCode)
        checks.requireAdmissibleAmount(command.maxAmount)
        checks.requireWindow(command.effectiveFrom, command.effectiveTo)
        checks.requireNotBeforeBusinessDate(organisation, command.effectiveFrom)
        checks.requireStartsAfterPredecessor(
            predecessor =
                store.latestApproved(
                    organisation,
                    subject,
                    command.operationClass,
                    command.currencyCode,
                ),
            from = command.effectiveFrom,
        )
        val limit = insertProposal(command, organisation, actor)
        audit.proposed(actor, limit)
        changes.proposed(actor, limit)
        return limit
    }

    /**
     * Withdraws a PENDING proposal. Only its proposer may withdraw it, and only while it is
     * pending: a refusal of the proposer check is recorded `DENIED`.
     */
    @Transactional
    fun withdraw(command: AuthorityLimitDecisionCommand): AuthorityLimit {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        checks.requireTenantOrganisation(
            AuthorityLimitAct.WITHDRAW,
            organisation,
            actor,
            command.limitId,
        )
        permissionGuard.requireTenantPermission(
            actor,
            organisation,
            AuthorityLimitPermissions.PROPOSE,
        )
        val before =
            store.lockById(organisation, command.limitId) ?: throw ResourceNotFoundException()
        requirePending(before)
        requireProposer(before, actor, organisation)
        if (!store.decide(organisation, before.id, AuthorityLimitStatus.WITHDRAWN, actor, null)) {
            throw notPending()
        }
        val after = requireNotNull(store.findById(organisation, before.id))
        audit.withdrawn(actor, after)
        changes.statusChanged(actor, AuthorityLimitStatus.PENDING, after, approvedBy = null)
        return after
    }

    /**
     * Approves a PENDING limit that another person proposed (#508, decisions K and L), superseding
     * the approved limit of the same key it follows. The act's order is the contract: the
     * permission, the pending row's lock, the proposer refusal, the self rule (which locks the role
     * of a role limit), the predecessor's lock, then the business date `FOR SHARE`; the predecessor
     * is superseded before the successor is decided. See [AuthorityLimitDecisions].
     */
    @Transactional
    fun approve(command: AuthorityLimitDecisionCommand): AuthorityLimit = decisions.approve(command)

    /**
     * Rejects a PENDING limit that another person proposed, with a reason of 1 to 500 code points.
     * A refusal that concerns the proposer is recorded `DENIED` before it is raised.
     */
    @Transactional
    fun reject(command: AuthorityLimitDecisionCommand): AuthorityLimit = decisions.reject(command)

    /** A bounded page of the tenant's limits, newest first, under `authority_limit.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun search(
        caller: TenantCaller,
        filter: AuthorityLimitFilter,
    ): AuthorityLimitPage {
        requireView(caller)
        requireValidPage(filter.page, filter.size)
        val scoped = filter.copy(organisationId = caller.activeOrganisationId)
        return AuthorityLimitPage(
            items = listing.search(scoped),
            totalItems = listing.count(scoped),
        )
    }

    /** One limit of any status, under `authority_limit.view`; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        caller: TenantCaller,
        limitId: UUID,
    ): AuthorityLimit {
        requireView(caller)
        return store.findById(caller.activeOrganisationId, limitId)
            ?: throw ResourceNotFoundException()
    }

    /** Requires the view the reads of the tenant's limits need (ADR 0030). */
    private fun requireView(caller: TenantCaller) {
        permissionGuard.requireTenantPermission(
            caller.actorId,
            caller.activeOrganisationId,
            AuthorityLimitPermissions.VIEW,
        )
    }

    private fun requirePending(limit: AuthorityLimit) {
        if (limit.status != AuthorityLimitStatus.PENDING) throw notPending()
    }

    /** Refuses a withdrawal by anyone but the proposer, recorded `DENIED` first (decision K). */
    private fun requireProposer(
        limit: AuthorityLimit,
        actor: UUID,
        organisation: UUID,
    ) {
        if (limit.proposedBy == actor) return
        audit.refused(
            AuthorityLimitAct.WITHDRAW,
            actor,
            organisation,
            limit.id,
            AuthorityLimitErrors.NOT_PROPOSER,
        )
        throw ForbiddenOperationException(
            code = AuthorityLimitErrors.NOT_PROPOSER,
            safeDetail = "Only the proposer may withdraw this limit.",
        )
    }

    /** Inserts the proposal; a second pending one for the same key is a conflict. */
    private fun insertProposal(
        command: ProposeAuthorityLimitCommand,
        organisation: UUID,
        actor: UUID,
    ): AuthorityLimit =
        try {
            store.insert(
                NewAuthorityLimit(
                    organisationId = organisation,
                    subjectType = command.subjectType,
                    roleId = command.roleId,
                    userId = command.userId,
                    operationClass = command.operationClass,
                    currencyCode = command.currencyCode,
                    maxAmount = command.maxAmount,
                    effectiveFrom = command.effectiveFrom,
                    effectiveTo = command.effectiveTo,
                    proposedBy = actor,
                ),
            )
        } catch (ex: DuplicateKeyException) {
            // Only the pending index means a second pending proposal; any other unique violation
            // is a defect and is rethrown rather than reported as a conflict.
            if (ex.mostSpecificCause.message?.contains(PENDING_INDEX) != true) throw ex
            throw ConflictException(
                code = AuthorityLimitErrors.PENDING_EXISTS,
                safeDetail = "A pending limit already exists for this subject, class and currency.",
                cause = ex,
            )
        }

    private fun notPending(): ConflictException =
        ConflictException(
            code = AuthorityLimitErrors.NOT_PENDING,
            safeDetail = "The limit is not pending.",
        )

    private companion object {
        /** The partial unique index of V63 that allows one pending proposal per key. */
        const val PENDING_INDEX = "uq_authority_limit_pending"
    }
}

/**
 * The approval and the rejection of a PENDING limit (#508, Task 7; ADR 0060 K and L). Kept apart
 * from [AuthorityLimitService] so that each class stays within Detekt's limits, as the closure
 * decisions of the business calendar are.
 */
private class AuthorityLimitDecisions(
    private val permissionGuard: PermissionGuard,
    private val store: AuthorityLimitStore,
    private val checks: AuthorityLimitChecks,
    private val audit: AuthorityLimitAudit,
    private val changes: AuthorityLimitChangeRecorder,
) {
    /**
     * Approves [command]'s limit. The lock order is the contract (decision H): the pending row,
     * then the role row (taken inside the self rule for a role subject), then the predecessor, then
     * the business date `FOR SHARE`. The predecessor is superseded before the successor is decided,
     * because `ex_authority_limit_no_overlap` is not deferrable. The act's own judgement reads no
     * limit row beyond these locks.
     */
    fun approve(command: AuthorityLimitDecisionCommand): AuthorityLimit {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        checks.requireTenantOrganisation(
            AuthorityLimitAct.APPROVE,
            organisation,
            actor,
            command.limitId,
        )
        permissionGuard.requireTenantPermission(
            actor,
            organisation,
            AuthorityLimitPermissions.APPROVE,
        )
        val successor = lockPending(organisation, command.limitId)
        requireNotProposer(AuthorityLimitAct.APPROVE, successor, actor, organisation)
        checks.requireNotSelfWithoutAssignSelf(
            act = AuthorityLimitAct.APPROVE,
            organisation = organisation,
            actor = actor,
            subject = AuthoritySubject(successor.subjectType, successor.subjectKey),
            limitId = successor.id,
        )
        val predecessor =
            store.lockLatestApproved(
                organisation,
                successor.subjectKey,
                successor.operationClass,
                successor.currencyCode,
            )
        checks.requireNotBeforeLockedBusinessDate(organisation, successor.effectiveFrom)
        checks.requireStartsAfterPredecessor(predecessor, successor.effectiveFrom)
        val superseded =
            predecessor
                ?.takeIf { it.windowReaches(successor.effectiveFrom) }
                ?.let { supersede(organisation, it, successor, actor) }
        if (!store.decide(organisation, successor.id, AuthorityLimitStatus.APPROVED, actor, null)) {
            throw notPending()
        }
        val after = requireNotNull(store.findById(organisation, successor.id))
        audit.approved(actor, after, superseded?.id)
        changes.statusChanged(actor, AuthorityLimitStatus.PENDING, after, approvedBy = actor)
        return after
    }

    /** Rejects [command]'s limit with a reason; the reason's length is the only thing audited. */
    fun reject(command: AuthorityLimitDecisionCommand): AuthorityLimit {
        val actor = command.caller.actorId
        val organisation = command.caller.activeOrganisationId
        checks.requireTenantOrganisation(
            AuthorityLimitAct.REJECT,
            organisation,
            actor,
            command.limitId,
        )
        permissionGuard.requireTenantPermission(
            actor,
            organisation,
            AuthorityLimitPermissions.APPROVE,
        )
        val reasonLength = checks.requireReason(command.reason)
        val before = lockPending(organisation, command.limitId)
        requireNotProposer(AuthorityLimitAct.REJECT, before, actor, organisation)
        if (!store.decide(
                organisation,
                before.id,
                AuthorityLimitStatus.REJECTED,
                actor,
                command.reason,
            )
        ) {
            throw notPending()
        }
        val after = requireNotNull(store.findById(organisation, before.id))
        audit.rejected(actor, after, reasonLength)
        changes.statusChanged(actor, AuthorityLimitStatus.PENDING, after, approvedBy = null)
        return after
    }

    /** Locks the limit `FOR UPDATE` (404 when it is not this tenant's) and requires it PENDING. */
    private fun lockPending(
        organisation: UUID,
        limitId: UUID,
    ): AuthorityLimit {
        val limit = store.lockById(organisation, limitId) ?: throw ResourceNotFoundException()
        if (limit.status != AuthorityLimitStatus.PENDING) throw notPending()
        return limit
    }

    /** Refuses a decision by the proposer, recorded `DENIED` first (decision K). */
    private fun requireNotProposer(
        act: AuthorityLimitAct,
        limit: AuthorityLimit,
        actor: UUID,
        organisation: UUID,
    ) {
        if (limit.proposedBy != actor) return
        audit.refused(act, actor, organisation, limit.id, AuthorityLimitErrors.SELF_DECISION)
        throw ForbiddenOperationException(
            code = AuthorityLimitErrors.SELF_DECISION,
            safeDetail = "The proposer may not decide this limit.",
        )
    }

    /**
     * Closes [predecessor] as superseded on the day before [successor] starts, and records the two
     * modifications of its row. The guarded write cannot lose a race: the row is locked.
     */
    private fun supersede(
        organisation: UUID,
        predecessor: AuthorityLimit,
        successor: AuthorityLimit,
        actor: UUID,
    ): AuthorityLimit {
        val ends = successor.effectiveFrom.minusDays(1)
        // Unreachable in practice: the predecessor is held FOR UPDATE by lockLatestApproved and the
        // guarded update only moves an APPROVED row, so a refusal here would be a defect.
        if (!store.supersede(organisation, predecessor.id, ends, actor)) throw notPending()
        val after = requireNotNull(store.findById(organisation, predecessor.id))
        changes.superseded(actor, predecessor, after)
        return after
    }

    private fun notPending(): ConflictException =
        ConflictException(
            code = AuthorityLimitErrors.NOT_PENDING,
            safeDetail = "The limit is not pending.",
        )
}
