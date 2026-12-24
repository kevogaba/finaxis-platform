package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberTransition
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/**
 * Submits a `DRAFT` application (ADR 0062 W2), by its author. Another member already holding one
 * of its identity numbers is found by the unique index, which aborts the transaction, so the
 * refusal is recorded here, after it, and names no other member and no value.
 */
@Service
class MemberSubmissionService(
    private val guard: MemberPermissionGuard,
    private val submission: MemberSubmissionTransaction,
    private val auditService: AuditService,
) {
    /** The submitted member. */
    fun submit(command: MemberActCommand): MemberRecord {
        val visibility =
            guard.mutationBranchVisibility(
                command.actor.actorId,
                command.actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        return try {
            submission.submit(command, visibility)
        } catch (duplicate: DuplicateIdentifierRefusal) {
            auditService.recordIndependently(
                MemberAuditCommands.denied(
                    MemberAuditActions.SUBMIT,
                    command.actor.actorId,
                    duplicate.member,
                    duplicate.refusal.code,
                ),
            )
            throw duplicate.refusal
        }
    }
}

/** Carries the member out of the rolled-back transaction so the refusal can be recorded. */
class DuplicateIdentifierRefusal(
    val member: MemberRecord,
    val refusal: ConflictException,
) : RuntimeException(refusal)

/** What a submission is judged by, read once in its transaction. */
@Component
class SubmissionBasis(
    private val businessDates: MemberBusinessDateLookup,
    private val policy: RegulatoryPolicy,
    private val bylaws: SocietyPolicy,
) {
    /** The application of the locked [member] on the held business date, under the pack. */
    fun context(member: MemberRecord): ApplicationContext {
        val businessDate =
            businessDates.lockCurrentBusinessDate(member.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        return ApplicationContext(
            member,
            businessDate,
            policy.forTenant(member.organisationId, businessDate),
            bylaws.forTenant(member.organisationId, businessDate),
            lockSignatories = true,
        )
    }
}

/** The writes of an accepted submission. */
@Component
class SubmissionCompletion(
    private val liveness: MemberIdentifierLiveness,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /**
     * Takes the identifiers live, then moves the draft to `SUBMITTED`.
     *
     * @throws DuplicateIdentifierRefusal when another member holds an identifier
     */
    fun complete(
        actorId: UUID,
        member: MemberRecord,
        bylawVersionId: String,
    ): MemberRecord {
        markLive(member, actorId)
        val submitted =
            stateChange.apply(
                actorId,
                member,
                MemberMove(
                    transition = MemberTransition.SUBMIT,
                    desired = member.copy(submittedBy = actorId, submittedAt = clock.instant()),
                    event = MemberEvents.APPLICATION_SUBMITTED,
                    metadata = mapOf("bylawVersionId" to bylawVersionId),
                ),
            )
        auditService.record(
            MemberAuditCommands.success(MemberAuditActions.SUBMIT, actorId, submitted),
        )
        return submitted
    }

    private fun markLive(
        member: MemberRecord,
        actorId: UUID,
    ) {
        try {
            liveness.markLive(member.organisationId, member.id, actorId)
        } catch (refusal: ConflictException) {
            if (refusal.code != MemberErrors.IDENTIFIER_DUPLICATE) throw refusal
            throw DuplicateIdentifierRefusal(member, refusal)
        }
    }
}

/** The transaction of a submission; only [MemberSubmissionService] calls it. */
@Component
class MemberSubmissionTransaction(
    private val draftLock: MemberDraftLock,
    private val basis: SubmissionBasis,
    private val requirements: MemberApplicationRequirements,
    private val completion: SubmissionCompletion,
) {
    /**
     * Checks in order (the first unmet one refuses), then completes.
     *
     * @throws DuplicateIdentifierRefusal when another member holds an identifier
     */
    @Transactional
    fun submit(
        command: MemberActCommand,
        visibility: MemberBranchVisibility,
    ): MemberRecord {
        val actor = command.actor
        val member =
            draftLock.lock(
                actor,
                visibility,
                DraftToChange(command.memberId, command.rowVersion, MemberAuditActions.SUBMIT),
            )
        val context = basis.context(member)
        requirements
            .checks(context)
            .asSequence()
            .flatMap { check -> check() }
            .firstOrNull()
            ?.let { throw it.refusal() }
        return completion.complete(
            actor.actorId,
            member,
            checkNotNull(context.bylaws).policyVersionId.toString(),
        )
    }
}
