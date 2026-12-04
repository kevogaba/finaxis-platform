package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.persistence.SystemActor
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import java.util.UUID

/**
 * The separation-of-duties controls every accounting state change shares, and the audit of their
 * refusals (#364, D8).
 *
 * One place, so the rule is the same in every service rather than re-derived beside each one:
 *
 * - [reconcile]: the actor and organisation a command names are the ambient request's, when there
 *   is one. A command is not a trust boundary (SEC-06): a caller naming another actor or tenant is
 *   refused before anything is read.
 * - [requireAccountableActor]: the system-actor sentinels never perform an act a person must
 *   perform. The ordinary permission check authorises them before consulting any grant, which is
 *   right for a background job and wrong for a close, an approval or a deactivation.
 * - [requireNotMaker] / [requireRecordedMakerOtherThan]: a checker is a person, and not one of the
 *   makers of the record; the second form fails **closed** when the record names no maker.
 * - [requireBreakGlass]: the break-glass permission check, its refusal audited.
 * - [requireStrandedDraftCancellation]: the administrator's recovery of a draft whose author can
 *   no longer act (#390).
 * - [requireReason]: a mandatory reason (or other mandatory typed text), its absence audited.
 *   Every accounting act that requires a reason checks it here (#389), so a refused attempt is
 *   never invisible.
 *
 * Every refusal here is recorded as a `DENIED` audit row through
 * [AuditService.recordIndependently] before it is raised, so it survives the rollback the refusal
 * causes: a refused self-approval, a refused break-glass attempt and a missing reason are exactly
 * what a detective control looks for (COA-11). The row is built by
 * [AccountingAuditCommands.denied] and carries the refusal's stable code, never its sentence.
 */
@Component
class AccountingControls(
    private val permissions: AccountingPermissionGuard,
    private val contexts: AccountingContextLookup,
    private val auditService: AuditService,
) {
    /** [AccountingContextLookup.reconcile]: the command's actor and tenant are the request's. */
    fun reconcile(
        actorId: UUID,
        organisationId: UUID,
    ) = contexts.reconcile(actorId, organisationId)

    /** Requires the break-glass [permissionCode], recording a refusal as `DENIED`. */
    fun requireBreakGlass(
        attempt: ControlAttempt,
        permissionCode: String,
    ) {
        try {
            permissions.requireBreakGlassPermission(
                attempt.actorId,
                attempt.organisationId,
                permissionCode,
            )
        } catch (ex: MissingPermissionException) {
            record(attempt, ex)
            throw ex
        }
    }

    /** Refuses a system-actor sentinel as the actor of [attempt]. */
    fun requireAccountableActor(attempt: ControlAttempt) {
        if (SystemActor.isSystemActor(attempt.actorId)) {
            refuse(
                attempt,
                ForbiddenOperationException(
                    code = PostingErrorCodes.SYSTEM_ACTOR_REFUSED,
                    safeDetail = "This accounting act must be performed by a person.",
                ),
            )
        }
    }

    /** Refuses a blank or missing [reason] with [failure]. */
    fun requireReason(
        attempt: ControlAttempt,
        reason: String?,
        failure: () -> ApplicationException,
    ) {
        if (reason.isNullOrBlank()) {
            refuse(attempt, failure())
        }
    }

    /**
     * The controls an administrator's cancellation of a stranded draft passes (#390), shared by the
     * GL account and the manual journal so the two cannot drift: the break-glass
     * [AccountingPermissions.ACCOUNTING_DRAFT_CANCEL], a person and never a system-actor sentinel,
     * and a mandatory reason of at most [MAX_CANCEL_REASON_LENGTH] code points. Each refusal but
     * the over-long reason is recorded `DENIED`; an over-long reason is a malformed request,
     * refused unaudited as the reversal and the rebuild refuse theirs. Run before the draft's lock.
     */
    fun requireStrandedDraftCancellation(
        attempt: ControlAttempt,
        reason: String?,
    ) {
        requireBreakGlass(attempt, AccountingPermissions.ACCOUNTING_DRAFT_CANCEL)
        requireAccountableActor(attempt)
        requireReason(attempt, reason) {
            InvalidOperationException(
                code = PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED,
                safeDetail = "Cancelling another author's draft requires a reason.",
            )
        }
        val text = requireNotNull(reason)
        if (text.codePointCount(0, text.length) > MAX_CANCEL_REASON_LENGTH) {
            throw InvalidOperationException(
                code = PostingErrorCodes.DRAFT_CANCEL_REASON_TOO_LONG,
                safeDetail =
                    "A cancellation reason is at most $MAX_CANCEL_REASON_LENGTH characters.",
            )
        }
    }

    /**
     * The checker rule: refuses the system actor, and an actor who is one of [makers]. A null
     * maker is a maker the record does not name, and constrains nothing; use
     * [requireRecordedMakerOtherThan] where an unnamed maker must refuse.
     */
    fun requireNotMaker(
        attempt: ControlAttempt,
        makers: Collection<UUID?>,
        failure: () -> ForbiddenOperationException,
    ) {
        requireAccountableActor(attempt)
        if (attempt.actorId in makers) {
            refuse(attempt, failure())
        }
    }

    /**
     * As [requireNotMaker] for one [maker] that the record must name: a null [maker] refuses too,
     * because a checker cannot be shown to differ from a maker nobody recorded (RUL-06).
     */
    fun requireRecordedMakerOtherThan(
        attempt: ControlAttempt,
        maker: UUID?,
        failure: () -> ForbiddenOperationException,
    ) {
        requireAccountableActor(attempt)
        if (maker == null || maker == attempt.actorId) {
            refuse(attempt, failure())
        }
    }

    /** Records [failure] as a `DENIED` row for [attempt], then raises it. */
    fun refuse(
        attempt: ControlAttempt,
        failure: ApplicationException,
    ): Nothing {
        record(attempt, failure)
        throw failure
    }

    /**
     * Writes the `DENIED` row in its own transaction. Best effort by design: the refusal is the
     * control, and a failure to write its record must not turn the refusal the caller is owed
     * into a 500. Two failures are caught: a [DataAccessException] from the write (an actor with
     * no `user_account` row trips `fk_audit_event_actor`), and a [TransactionException] from
     * opening the `REQUIRES_NEW` transaction (an exhausted pool raises
     * `CannotCreateTransactionException`). A lost security record is logged at `ERROR`, so it
     * alerts, with the exception's class name and the refusal code only, never a message
     * (`V24`). A system actor's row stores no `actor_user_id`, so the sentinels never trip the
     * foreign key.
     */
    private fun record(
        attempt: ControlAttempt,
        failure: ApplicationException,
    ) {
        try {
            auditService.recordIndependently(
                AccountingAuditCommands.denied(
                    actorId = attempt.actorId,
                    organisationId = attempt.organisationId,
                    action = attempt.action,
                    resourceType = attempt.resourceType,
                    resourceId = attempt.resourceId,
                    refusalCode = failure.code,
                    permissionCode = (failure as? MissingPermissionException)?.permissionCode,
                    branchId = attempt.branchId,
                ),
            )
        } catch (ex: DataAccessException) {
            logLostRecord(failure, ex)
        } catch (ex: TransactionException) {
            logLostRecord(failure, ex)
        }
    }

    private fun logLostRecord(
        failure: ApplicationException,
        cause: RuntimeException,
    ) {
        log.error(
            "DENIED accounting audit row not recorded for refusal {}: {}",
            failure.code,
            cause.javaClass.name,
        )
    }

    private companion object {
        val log = LoggerFactory.getLogger(AccountingControls::class.java)

        /** The longest stranded-draft cancellation reason: the reversal's and the rebuild's. */
        const val MAX_CANCEL_REASON_LENGTH = 500
    }
}

/**
 * One attempt at a controlled accounting act: who, in which tenant, which act (its audit action)
 * and on which record. The identity a `DENIED` row is written under. [resourceId] is null only
 * for an act that would have created the record, refused before it existed (a manual-journal
 * draft with a blank title or narrative, #389).
 */
data class ControlAttempt(
    val actorId: UUID,
    val organisationId: UUID,
    val action: String,
    val resourceType: String,
    val resourceId: UUID?,
    val branchId: UUID? = null,
)
