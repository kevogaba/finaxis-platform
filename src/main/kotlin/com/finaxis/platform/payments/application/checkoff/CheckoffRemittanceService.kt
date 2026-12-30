package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.CheckoffShortfallSwitch
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.RemittanceAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.domain.CheckoffCreditingRequested
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.CheckoffRemittanceUploaded
import com.finaxis.platform.payments.domain.CheckoffVariance
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** What an employer deducted, as its file says. The string form holds no byte of it. */
class UploadRemittanceCommand(
    val cycleId: UUID,
    val fileProfileId: UUID,
    val content: ByteArray,
) {
    override fun toString(): String =
        "UploadRemittanceCommand(cycleId=$cycleId, content=[redacted])"
}

/** The employer's payment a file explains, and who stays unpaid when it is short. */
data class SubmitRemittance(
    val receiptId: UUID,
    val unpaid: List<UnpaidLine>,
    /** Everybody of these differences stays unpaid in full, unless [unpaid] names them. */
    val unpaidVariances: Set<CheckoffVariance> = emptySet(),
)

/** Keeps the file of a remittance, and asks for the work that follows an act. */
@Component
class CheckoffRemittanceFiles(
    private val documents: DocumentStore,
    private val events: TransitionEventPublisher,
) {
    /** Keeps [content] encrypted. **Call it first in the transaction, before any row lock.** */
    fun store(
        actor: PaymentActor,
        content: ByteArray,
    ): UUID =
        documents.store(
            actor.organisationId,
            content,
            DocumentContentType.DATA_FILE.mediaType,
            actor.actorId,
            setOf(DocumentContentType.DATA_FILE),
        )

    /** Destroys the file of a remittance that is dropped. */
    fun destroy(
        remittance: CheckoffRemittance,
        actorId: UUID,
    ) = documents.requestPurge(remittance.organisationId, remittance.storedObjectId, actorId)

    /** Asks for the file to be read, after the commit. */
    fun uploaded(remittance: CheckoffRemittance) =
        events.publish(CheckoffRemittanceUploaded(remittance.organisationId, remittance.id))

    /** Asks for everybody who was paid for to be credited, after the commit. */
    fun approved(remittance: CheckoffRemittance) =
        events.publish(
            CheckoffCreditingRequested(
                remittance.organisationId,
                remittance.id,
                remittance.rowVersion,
            ),
        )
}

/**
 * Takes in what an employer says it deducted and joins it to the employer's payment (#581,
 * ADR 0067 M15). A payment that covers the file is credited without a second person: it matches
 * what the society asked for or what the employer states. When it is short, a person marks who
 * stays unpaid and another approves, unless the tenant switched that off (ADR 0066).
 *
 * Locks: the cycle, the remittance, the employer's receipt, then the business date.
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of six acts; each is used directly.
class CheckoffRemittanceService(
    private val guard: PaymentPermissionGuard,
    private val cycles: CheckoffStore,
    private val remittances: CheckoffRemittanceStore,
    private val checks: CheckoffChecks,
    private val payment: RemittancePaymentChecks,
    private val files: CheckoffRemittanceFiles,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: CheckoffShortfallSwitch,
    private val auditService: AuditService,
) {
    /** Stores the file and queues its reading. */
    fun upload(
        actor: PaymentActor,
        command: UploadRemittanceCommand,
    ): CheckoffRemittanceView {
        require(actor, PaymentPermissions.CHECKOFF_PREPARE)
        val digest = digest(command.content)
        requireTaking(cycleOf(actor, command.cycleId), digest)
        val storedObjectId = files.store(actor, command.content)
        val cycle = cycleOf(actor, command.cycleId, forUpdate = true)
        requireTaking(cycle, digest)
        checks.requireProfile(
            actor.organisationId,
            command.fileProfileId,
            FileKind.CHECKOFF_REMITTANCE,
        )
        val remittance =
            remittances.insert(
                cycle,
                NewCheckoffRemittance(command.fileProfileId, storedObjectId, digest),
                actor.actorId,
            )
        files.uploaded(remittance)
        audit(PaymentAuditActions.REMITTANCE_UPLOAD, actor, remittance)
        return CheckoffRemittanceView(remittance, cycle.currencyCode)
    }

    /** Names the employer's payment and, when it is short, who stays unpaid. */
    fun submit(
        actor: PaymentActor,
        remittanceId: UUID,
        command: SubmitRemittance,
    ): CheckoffRemittanceView {
        require(actor, PaymentPermissions.CHECKOFF_PREPARE)
        val (cycle, remittance) = lock(actor, remittanceId)
        requireStatus(remittance, CheckoffRemittanceStatus.READ)
        val unpaid = payment.checked(cycle, remittance, command)
        checks.today(actor.organisationId)
        val submitted =
            remittances.submit(remittance, command.receiptId, unpaid, actor.actorId)
        if (submitted.status == CheckoffRemittanceStatus.APPROVED) credit(cycle, submitted, actor)
        audit(PaymentAuditActions.REMITTANCE_SUBMIT, actor, submitted)
        return CheckoffRemittanceView(submitted, cycle.currencyCode)
    }

    /** Agrees to who stays unpaid, so that everybody else is credited. */
    fun approve(
        actor: PaymentActor,
        remittanceId: UUID,
    ): CheckoffRemittanceView {
        val act = PaymentAuditActions.REMITTANCE_APPROVE
        require(actor, PaymentPermissions.CHECKOFF_APPROVE)
        val (cycle, remittance) = lock(actor, remittanceId)
        requireStatus(remittance, CheckoffRemittanceStatus.PENDING)
        if (remittance.proposal?.by == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(act, actor, remittance)
        }
        checks.today(actor.organisationId)
        val approved =
            remittances.decide(remittance, CheckoffRemittanceStatus.APPROVED, null, actor.actorId)
        credit(cycle, approved, actor)
        audit(act, actor, approved)
        return CheckoffRemittanceView(approved, cycle.currencyCode)
    }

    /** Refuses who stays unpaid, with a reason; the file is uploaded again to start over. */
    fun reject(
        actor: PaymentActor,
        remittanceId: UUID,
        reason: String?,
    ): CheckoffRemittanceView {
        val act = PaymentAuditActions.REMITTANCE_REJECT
        require(actor, PaymentPermissions.CHECKOFF_APPROVE)
        val (cycle, remittance) = lock(actor, remittanceId)
        requireStatus(remittance, CheckoffRemittanceStatus.PENDING)
        val stated = requirePaymentReason(reason)
        if (remittance.proposal?.by == actor.actorId) denySelfDecision(act, actor, remittance)
        val rejected =
            remittances.decide(remittance, CheckoffRemittanceStatus.REJECTED, stated, actor.actorId)
        files.destroy(rejected, actor.actorId)
        audit(act, actor, rejected)
        return CheckoffRemittanceView(rejected, cycle.currencyCode)
    }

    /** Drops a file nobody was credited from; once it waits for a decision, only its maker does. */
    fun withdraw(
        actor: PaymentActor,
        remittanceId: UUID,
    ): CheckoffRemittanceView {
        val act = PaymentAuditActions.REMITTANCE_WITHDRAW
        require(actor, PaymentPermissions.CHECKOFF_PREPARE)
        val (cycle, remittance) = lock(actor, remittanceId)
        requireStatus(
            remittance,
            CheckoffRemittanceStatus.READ,
            CheckoffRemittanceStatus.PENDING,
        )
        if (remittance.proposal != null && remittance.proposal.by != actor.actorId) {
            deny(
                act,
                actor,
                remittance,
                PaymentErrors.REMITTANCE_NOT_PROPOSER,
                "Only the person who submitted this remittance may withdraw it.",
            )
        }
        val withdrawn =
            remittances.decide(remittance, CheckoffRemittanceStatus.WITHDRAWN, null, actor.actorId)
        files.destroy(withdrawn, actor.actorId)
        audit(act, actor, withdrawn)
        return CheckoffRemittanceView(withdrawn, cycle.currencyCode)
    }

    /** Asks for the crediting to go on where it stopped, such as when the business day closed. */
    fun resume(
        actor: PaymentActor,
        remittanceId: UUID,
    ): CheckoffRemittanceView {
        require(actor, PaymentPermissions.CHECKOFF_PREPARE)
        val (cycle, remittance) = lock(actor, remittanceId)
        requireStatus(remittance, CheckoffRemittanceStatus.APPROVED)
        checks.today(actor.organisationId)
        val resumed = remittances.touch(remittance, actor.actorId)
        files.approved(resumed)
        audit(PaymentAuditActions.REMITTANCE_RESUME, actor, resumed)
        return CheckoffRemittanceView(resumed, cycle.currencyCode)
    }

    private fun credit(
        cycle: CheckoffCycle,
        remittance: CheckoffRemittance,
        actor: PaymentActor,
    ) {
        cycles.mark(cycle, CheckoffCycleStatus.REMITTED, actor.actorId)
        files.approved(remittance)
    }

    /** A cycle that has a schedule, is not over and waits for no other file takes this one. */
    private fun requireTaking(
        cycle: CheckoffCycle,
        digest: String,
    ) {
        if (cycle.status !in TAKING) {
            conflict(
                PaymentErrors.CHECKOFF_STATE,
                "The cycle takes a remittance once it has a schedule and until it is closed.",
            )
        }
        checks.requireNothingUndecided(cycle)
        if (remittances.isKnown(cycle, digest)) {
            conflict(PaymentErrors.REMITTANCE_DUPLICATE, "The cycle has this file already.")
        }
    }

    private fun cycleOf(
        actor: PaymentActor,
        cycleId: UUID,
        forUpdate: Boolean = false,
    ): CheckoffCycle =
        cycles.find(actor.organisationId, cycleId, forUpdate) ?: throw ResourceNotFoundException()

    private fun lock(
        actor: PaymentActor,
        remittanceId: UUID,
    ): Pair<CheckoffCycle, CheckoffRemittance> {
        val organisation = actor.organisationId
        val seen = remittances.find(organisation, remittanceId) ?: throw ResourceNotFoundException()
        val cycle = cycleOf(actor, seen.cycleId, forUpdate = true)
        return cycle to checkNotNull(remittances.find(organisation, remittanceId, forUpdate = true))
    }

    private fun requireStatus(
        remittance: CheckoffRemittance,
        vararg statuses: CheckoffRemittanceStatus,
    ) {
        if (remittance.status !in statuses) {
            conflict(PaymentErrors.REMITTANCE_STATE, "The remittance is ${remittance.status}.")
        }
    }

    private fun require(
        actor: PaymentActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        remittance: CheckoffRemittance,
    ) = auditService.record(RemittanceAuditCommands.of(action, actor.actorId, remittance))

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        remittance: CheckoffRemittance,
    ): Nothing =
        deny(
            action,
            actor,
            remittance,
            PaymentErrors.REMITTANCE_SELF_DECISION,
            "The person who marked who stays unpaid may not decide on it.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        remittance: CheckoffRemittance,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            RemittanceAuditCommands.of(action, actor.actorId, remittance, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun digest(content: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))

    private companion object {
        val TAKING =
            setOf(
                CheckoffCycleStatus.SCHEDULED,
                CheckoffCycleStatus.REMITTED,
                CheckoffCycleStatus.RECONCILED,
            )
    }
}
