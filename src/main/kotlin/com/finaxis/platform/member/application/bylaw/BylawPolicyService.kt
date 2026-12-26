package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.BylawStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** A whole by-law version, proposed by the caller to start on [effectiveFrom]. */
data class ProposeBylawCommand(
    val actor: MemberActor,
    val effectiveFrom: LocalDate,
    val parameters: List<BylawParameterInput>,
)

/**
 * The tenant's by-law versions (ADR 0062 D6, P13; #534): a proposer proposes and may withdraw, and
 * a second person approves or rejects (the proposer too while the tenant's switch is off). Every
 * act checks its permission first, and writes its audit row and change-log rows in the same
 * transaction. Reads need `bylaw.view`, tenant-wide, since by-laws carry no branch.
 */
@Service
class BylawPolicyService(
    private val guard: MemberPermissionGuard,
    private val store: BylawPolicyStore,
    private val checks: BylawPolicyChecks,
    private val decisions: BylawPolicyDecisions,
    private val auditService: AuditService,
    private val changes: BylawChangeRecorder,
) {
    /** Proposes a version, which waits as `PENDING` for a second person. */
    @Transactional
    fun propose(command: ProposeBylawCommand): BylawPolicyVersion {
        val actor = command.actor
        val organisation = actor.organisationId
        require(actor, MemberPermissions.BYLAW_PROPOSE)
        checks.requireCalendarDate(command.effectiveFrom)
        val parameters =
            BylawParameterCatalog.check(
                command.parameters,
                checks.functionalCurrency(organisation),
            )
        checks.requireStartInWindow(organisation, command.effectiveFrom, lock = false)
        checks.requireAfter(
            store.latestApproved(organisation, forUpdate = false),
            command.effectiveFrom,
        )
        checks.requireWithinLaw(
            organisation,
            command.effectiveFrom,
            parameters,
            command.parameters,
        )
        val version = insert(command, parameters)
        auditService.record(
            MemberAuditCommands.bylaw(
                MemberAuditActions.BYLAW_PROPOSE,
                actor.actorId,
                version,
            ),
        )
        changes.proposed(actor.actorId, version)
        return version
    }

    /** Withdraws a PENDING version; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: MemberActor,
        versionId: UUID,
    ): BylawPolicyVersion {
        require(actor, MemberPermissions.BYLAW_PROPOSE)
        val pending = checks.lockPending(actor.organisationId, versionId)
        if (pending.proposedBy != actor.actorId) {
            checks.deny(
                MemberAuditActions.BYLAW_WITHDRAW,
                actor,
                pending,
                BylawErrors.NOT_PROPOSER,
                "Only the proposer may withdraw these by-laws.",
            )
        }
        if (!store.decide(
                actor.organisationId,
                pending.id,
                BylawStatus.WITHDRAWN,
                actor.actorId,
                null,
            )
        ) {
            throw checks.notPending()
        }
        val after = requireNotNull(store.find(actor.organisationId, pending.id))
        auditService.record(
            MemberAuditCommands.bylaw(
                MemberAuditActions.BYLAW_WITHDRAW,
                actor.actorId,
                after,
            ),
        )
        changes.statusChanged(actor.actorId, BylawStatus.PENDING, after)
        return after
    }

    /** Approves a PENDING version another person proposed; see [BylawPolicyDecisions]. */
    @Transactional
    fun approve(
        actor: MemberActor,
        versionId: UUID,
    ): BylawPolicyVersion = decisions.approve(actor, versionId)

    /** Rejects a PENDING version another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: MemberActor,
        versionId: UUID,
        reason: String?,
    ): BylawPolicyVersion = decisions.reject(actor, versionId, reason)

    /** A page of the tenant's versions, highest number first, each with its legal breaches. */
    @GatedRead
    @Transactional(readOnly = true)
    fun search(
        actor: MemberActor,
        filter: BylawPolicyFilter,
    ): FlaggedBylawPage {
        require(actor, MemberPermissions.BYLAW_VIEW)
        requireValidPage(filter.page, filter.size)
        val page = store.search(actor.organisationId, filter)
        return FlaggedBylawPage(page.items.map(checks::flagged), page.totalItems)
    }

    /** One version of any status, with its legal breaches; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: MemberActor,
        versionId: UUID,
    ): FlaggedBylawVersion {
        require(actor, MemberPermissions.BYLAW_VIEW)
        val version =
            store.find(actor.organisationId, versionId) ?: throw ResourceNotFoundException()
        return checks.flagged(version)
    }

    private fun require(
        actor: MemberActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }

    /** A second pending version, or a number taken by a concurrent proposal, is a 409. */
    private fun insert(
        command: ProposeBylawCommand,
        parameters: Map<BylawParameterKey, Any>,
    ): BylawPolicyVersion {
        val organisation = command.actor.organisationId
        return try {
            store.insert(
                NewBylawPolicyVersion(
                    organisationId = organisation,
                    versionNumber = store.nextVersionNumber(organisation),
                    effectiveFrom = command.effectiveFrom,
                    proposedBy = command.actor.actorId,
                    parameters = parameters,
                ),
            )
        } catch (ex: DuplicateKeyException) {
            val message = ex.mostSpecificCause.message.orEmpty()
            val code =
                when {
                    PENDING_INDEX in message -> BylawErrors.PENDING_EXISTS
                    NUMBER_CONSTRAINT in message -> BylawErrors.VERSION_CONFLICT
                    else -> throw ex
                }
            throw ConflictException(
                code = code,
                safeDetail = "Another by-law proposal is pending or was just made.",
                cause = ex,
            )
        }
    }

    private companion object {
        const val PENDING_INDEX = "uq_bylaw_policy_version_pending"
        const val NUMBER_CONSTRAINT = "uq_bylaw_policy_version_number"
    }
}
