package com.finaxis.platform.lending.application.insider

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingApprovalAct
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.LendingDecisions
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.application.requireWithinAYear
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The register of the members who lead the society, work for it or are related to those who do
 * (#606, ADR 0069 N3). It decides which loans go to the board and links a member to their staff
 * login, so an entry and its end each take a second person. An entry is never edited: it is ended
 * and stated again.
 */
@Service
class LoanInsiderService(
    private val guard: LendingPermissionGuard,
    private val insiders: LoanInsiderStore,
    private val checks: InsiderChecks,
    private val decisions: LendingDecisions,
    private val auditService: AuditService,
) {
    /** Proposes an entry. */
    @Transactional
    fun propose(
        actor: LendingActor,
        terms: InsiderTerms,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_PROPOSE)
        checks.requireAdmissible(actor.organisationId, terms)
        val entry =
            try {
                insiders.insert(actor.organisationId, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LendingErrors.INSIDER_EXISTS,
                    "The member already has this entry, or it waits for a decision.",
                    ex,
                )
            }
        record(actor, entry, LendingAuditActions.INSIDER_PROPOSE)
        return entry
    }

    /** Approves an entry another person proposed; its terms are checked again. */
    @Transactional
    fun approve(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_APPROVE)
        val pending = lockPending(actor, insiderId)
        val action = LendingAuditActions.INSIDER_APPROVE
        val own = decisions.requireApprover(actor, pending, LendingApprovalAct.INSIDER, action)
        checks.requireAdmissible(actor.organisationId, pending.terms)
        return decide(actor, pending, DecisionStatus.APPROVED)
            .also { record(actor, it, action, own) }
    }

    /** Rejects an entry another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: LendingActor,
        insiderId: UUID,
        reason: String?,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_APPROVE)
        val stated = requireReason(reason)
        val pending = lockPending(actor, insiderId)
        val action = LendingAuditActions.INSIDER_REJECT
        decisions.requireRejecter(actor, pending, action)
        return decide(actor, pending, DecisionStatus.REJECTED, stated)
            .also { record(actor, it, action) }
    }

    /** Withdraws an entry; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_PROPOSE)
        val pending = lockPending(actor, insiderId)
        val action = LendingAuditActions.INSIDER_WITHDRAW
        decisions.requireProposer(actor, pending, action)
        return decide(actor, pending, DecisionStatus.WITHDRAWN)
            .also { record(actor, it, action) }
    }

    /** One entry of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_VIEW)
        return insiders.find(actor.organisationId, insiderId) ?: throw ResourceNotFoundException()
    }

    /** A page of entries, newest first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: LendingActor,
        filter: InsiderFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanInsider> {
        require(actor, LendingPermissions.INSIDER_VIEW)
        requireValidPage(page, size)
        return insiders.list(actor.organisationId, filter, page, size)
    }

    private fun lockPending(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider {
        val entry =
            insiders.find(actor.organisationId, insiderId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        decisions.requirePending(entry)
        return entry
    }

    private fun decide(
        actor: LendingActor,
        entry: LoanInsider,
        to: DecisionStatus,
        reason: String? = null,
    ): LoanInsider {
        check(insiders.decide(entry, to, actor.actorId, reason)) {
            "The locked pending entry was not decided."
        }
        return checkNotNull(insiders.find(entry.organisationId, entry.id))
    }

    private fun record(
        actor: LendingActor,
        entry: LoanInsider,
        action: String,
        own: Boolean = false,
    ) {
        auditService.record(LendingAuditCommands.about(action, actor.actorId, entry, own))
    }

    private fun require(
        actor: LendingActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
}

/**
 * The end of an entry of the insider register. Somebody asks for it, a second person agrees, and
 * until then the entry counts as before.
 */
@Service
class InsiderEndService(
    private val guard: LendingPermissionGuard,
    private val insiders: LoanInsiderStore,
    private val tenants: LendingTenantLookup,
    private val decisions: LendingDecisions,
    private val auditService: AuditService,
) {
    /** Asks for an approved entry to end after [endsOn], from today to one year ahead. */
    @Transactional
    fun propose(
        actor: LendingActor,
        insiderId: UUID,
        endsOn: LocalDate,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_PROPOSE)
        val entry = lock(actor, insiderId)
        if (entry.decision.status != DecisionStatus.APPROVED || entry.end != null) {
            conflict(
                LendingErrors.INSIDER_NOT_CURRENT,
                "Only an approved entry that has no end yet can be ended.",
            )
        }
        requireEnd(entry, endsOn, tenants.requireBusinessDate(actor.organisationId))
        check(insiders.proposeEnd(entry, endsOn, actor.actorId)) { "The entry was not changed." }
        return recorded(actor, entry, LendingAuditActions.INSIDER_END_PROPOSE)
    }

    /** Agrees to an end another person asked for, on the day they asked for. */
    @Transactional
    fun approve(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_APPROVE)
        val entry = lock(actor, insiderId)
        val end = requireWaiting(entry)
        val action = LendingAuditActions.INSIDER_END_APPROVE
        val own =
            decisions.requireApprover(
                actor,
                entry,
                LendingApprovalAct.INSIDER,
                action,
                proposedBy = end.proposedBy,
            )
        check(insiders.agreeEnd(entry, actor.actorId)) { "The entry was not changed." }
        return recorded(actor, entry, action, own)
    }

    /**
     * Drops an end that waits, which leaves the entry as it was. Anybody who may propose can,
     * because staying on the register is the careful side.
     */
    @Transactional
    fun cancel(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider {
        require(actor, LendingPermissions.INSIDER_PROPOSE)
        val entry = lock(actor, insiderId)
        requireWaiting(entry)
        check(insiders.dropEnd(entry, actor.actorId)) { "The entry was not changed." }
        return recorded(actor, entry, LendingAuditActions.INSIDER_END_CANCEL)
    }

    private fun requireEnd(
        entry: LoanInsider,
        endsOn: LocalDate,
        today: LocalDate,
    ) {
        if (endsOn.isBefore(today) || endsOn.isBefore(entry.terms.effectiveFrom)) {
            invalid(
                LendingErrors.INSIDER_END_INVALID,
                "The entry ends on or after the business date and its own start.",
                "ends_on",
            )
        }
        requireWithinAYear(endsOn, today)
    }

    private fun requireWaiting(entry: LoanInsider): InsiderEnd =
        entry.end?.takeIf { it.agreedBy == null } ?: conflict(
            LendingErrors.INSIDER_END_NOT_ASKED,
            "No end of this entry waits for a decision.",
        )

    private fun lock(
        actor: LendingActor,
        insiderId: UUID,
    ): LoanInsider =
        insiders.find(actor.organisationId, insiderId, forUpdate = true)
            ?: throw ResourceNotFoundException()

    private fun recorded(
        actor: LendingActor,
        entry: LoanInsider,
        action: String,
        own: Boolean = false,
    ): LoanInsider {
        val after = checkNotNull(insiders.find(entry.organisationId, entry.id))
        auditService.record(LendingAuditCommands.about(action, actor.actorId, after, own))
        return after
    }

    private fun require(
        actor: LendingActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
}
