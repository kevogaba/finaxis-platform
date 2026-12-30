package com.finaxis.platform.deposits.application.unclaimed

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.requireDepositReason
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.UnclaimedCaseStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Takes a case of unclaimed savings from the notice to a proposal (#599, ADR 0068 N10): somebody
 * is told, the days of the law pass, and one person proposes that the money leaves. What that does
 * is [UnclaimedCaseApproval]'s.
 */
@Service
@Transactional
class UnclaimedCaseService(
    private val guard: DepositPermissionGuard,
    private val access: UnclaimedCaseAccess,
    private val cases: UnclaimedCaseStore,
    private val auditService: AuditService,
    private val tenants: DepositTenantLookup,
    private val documents: DocumentStore,
) {
    /**
     * Records on which days the member and their next of kin were told; one left out keeps its
     * day. The notice runs from the latest of them.
     */
    fun notify(
        actor: DepositActor,
        id: UUID,
        memberToldOn: LocalDate?,
        kinToldOn: LocalDate?,
    ): UnclaimedCase {
        val case =
            hold(actor, DepositPermissions.UNCLAIMED_ASSET_MANAGE, id, UNDECIDED).case
        val stated = listOfNotNull(memberToldOn, kinToldOn)
        val today = today(actor.organisationId)
        if (stated.isEmpty() || stated.any { it < case.presumedOn || it > today }) {
            invalid(
                UnclaimedErrors.NOTICE_INVALID,
                "State when the member or their next of kin was told: a day since the savings " +
                    "are unclaimed, and not after today.",
            )
        }
        val member = memberToldOn ?: case.notice?.memberToldOn
        val kin = kinToldOn ?: case.notice?.kinToldOn
        val last = listOfNotNull(member, kin).max()
        val endsOn = last.plusDays(case.rule.noticeDays.toLong())
        return done(
            DepositAuditActions.UNCLAIMED_NOTIFY,
            actor,
            case.copy(
                status = UnclaimedCaseStatus.NOTIFIED,
                notice = UnclaimedNotice(member, kin, endsOn),
            ),
        )
    }

    /**
     * Attaches [content] as the minute of the general meeting, in place of an earlier one, which
     * is destroyed.
     */
    fun attachMinute(
        actor: DepositActor,
        id: UUID,
        content: ByteArray,
        contentType: String,
    ): UnclaimedCase {
        val permission = DepositPermissions.UNCLAIMED_ASSET_MANAGE
        access.requireIn(access.find(actor, visibility(actor, permission), id), UNDECIDED)
        // The document store asks to be called before any row lock.
        val stored = documents.store(actor.organisationId, content, contentType, actor.actorId)
        val case = hold(actor, permission, id, UNDECIDED).case
        val after =
            done(
                DepositAuditActions.UNCLAIMED_ATTACH_MINUTE,
                actor,
                case.copy(meetingDocumentId = stored),
            )
        case.meetingDocumentId?.let {
            documents.requestPurge(actor.organisationId, it, actor.actorId)
        }
        return after
    }

    /** Proposes that the money goes where the law says, once the notice is over. */
    fun propose(
        actor: DepositActor,
        id: UUID,
    ): UnclaimedCase {
        val case =
            hold(
                actor,
                DepositPermissions.UNCLAIMED_ASSET_MANAGE,
                id,
                setOf(UnclaimedCaseStatus.NOTIFIED),
            ).case
        if (today(actor.organisationId) <= checkNotNull(case.notice).endsOn) {
            conflict(UnclaimedErrors.NOTICE_RUNNING, "The notice to the member is not over.")
        }
        if (case.rule.needsGeneralMeeting && case.meetingDocumentId == null) {
            conflict(
                UnclaimedErrors.MINUTE_REQUIRED,
                "Attach the minute of the general meeting that agreed first.",
            )
        }
        return done(
            DepositAuditActions.UNCLAIMED_PROPOSE,
            actor,
            case.copy(
                status = UnclaimedCaseStatus.PENDING,
                proposedBy = actor.actorId,
                returnReason = null,
            ),
        )
    }

    /** Takes back what the caller proposed. */
    fun withdraw(
        actor: DepositActor,
        id: UUID,
    ): UnclaimedCase {
        val case =
            hold(actor, DepositPermissions.UNCLAIMED_ASSET_MANAGE, id, PENDING).case
        if (case.proposedBy != actor.actorId) {
            access.deny(
                DepositAuditActions.UNCLAIMED_WITHDRAW,
                actor,
                case,
                UnclaimedErrors.NOT_PROPOSER,
                "Only the person who proposed may withdraw this.",
            )
        }
        return done(DepositAuditActions.UNCLAIMED_WITHDRAW, actor, case.sentBack(null))
    }

    /** Sends a proposal back with a reason; never the person who proposed, who withdraws. */
    fun reject(
        actor: DepositActor,
        id: UUID,
        reason: String?,
    ): UnclaimedCase {
        val stated = requireDepositReason(reason)
        val case =
            hold(actor, DepositPermissions.UNCLAIMED_ASSET_APPROVE, id, PENDING).case
        if (case.proposedBy == actor.actorId) {
            access.deny(
                DepositAuditActions.UNCLAIMED_REJECT,
                actor,
                case,
                UnclaimedErrors.SELF_DECISION,
                "The person who proposed may not decide this.",
            )
        }
        return done(DepositAuditActions.UNCLAIMED_REJECT, actor, case.sentBack(stated))
    }

    /** Records that the member claimed the money from the authority, under its [reference]. */
    fun reclaim(
        actor: DepositActor,
        id: UUID,
        reference: String?,
    ): UnclaimedCase {
        if (reference.isNullOrBlank() ||
            reference.codePointCount(0, reference.length) > MAX_REFERENCE
        ) {
            invalid(
                UnclaimedErrors.REFERENCE_INVALID,
                "State the authority's reference, in at most $MAX_REFERENCE characters.",
            )
        }
        val case =
            hold(
                actor,
                DepositPermissions.UNCLAIMED_ASSET_MANAGE,
                id,
                setOf(UnclaimedCaseStatus.REMITTED),
            ).case
        return done(
            DepositAuditActions.UNCLAIMED_RECLAIM,
            actor,
            case.copy(status = UnclaimedCaseStatus.RECLAIMED, externalReference = reference),
        )
    }

    private fun hold(
        actor: DepositActor,
        permission: String,
        id: UUID,
        states: Set<UnclaimedCaseStatus>,
    ): HeldCase = access.hold(actor, visibility(actor, permission), id, states)

    private fun visibility(
        actor: DepositActor,
        permission: String,
    ): DepositBranchVisibility =
        guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    /** Stores what [actor] made of the held case [after], and records that they did [action]. */
    private fun done(
        action: String,
        actor: DepositActor,
        after: UnclaimedCase,
    ): UnclaimedCase {
        val stored = cases.update(after, actor.actorId)
        auditService.record(DepositAuditCommands.unclaimed(action, actor.actorId, stored))
        return stored
    }

    private fun UnclaimedCase.sentBack(reason: String?) =
        copy(
            status = UnclaimedCaseStatus.NOTIFIED,
            proposedBy = null,
            proposedAt = null,
            returnReason = reason,
        )

    private fun today(organisationId: UUID): LocalDate =
        tenants.currentBusinessDate(organisationId)
            ?: conflict(
                DepositProductErrors.BUSINESS_DATE_MISSING,
                "The organisation has no business date.",
            )

    private companion object {
        const val MAX_REFERENCE = 200
        val UNDECIDED = setOf(UnclaimedCaseStatus.OPEN, UnclaimedCaseStatus.NOTIFIED)
        val PENDING = setOf(UnclaimedCaseStatus.PENDING)
    }
}
