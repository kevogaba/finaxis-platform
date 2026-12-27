package com.finaxis.platform.payments.application.statement

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import com.finaxis.platform.payments.domain.StatementPeriod
import com.finaxis.platform.payments.domain.StatementUploaded
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.UUID

/** A statement file of one settlement account. The string form holds no byte of it. */
class UploadStatementCommand(
    val actor: PaymentActor,
    val settlementAccountId: UUID,
    val period: StatementPeriod,
    val content: ByteArray,
) {
    override fun toString(): String =
        "UploadStatementCommand(settlementAccountId=$settlementAccountId, content=[redacted])"
}

/** Keeps a statement file and asks for it to be read. */
@Component
class StatementFiles(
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

    /** Asks for the file to be read, after the commit. */
    fun uploaded(import: StatementImport) =
        events.publish(StatementUploaded(import.organisationId, import.id))
}

/**
 * Takes in the statement file of a settlement account (#571, ADR 0067 M9). It needs no second
 * person: a statement moves nothing by itself. The same file is taken once for an account, unless
 * it was refused. It is read afterwards, by [StatementParsing].
 */
@Service
class StatementImportService(
    private val guard: PaymentPermissionGuard,
    private val accounts: SettlementAccountStore,
    private val statements: StatementStore,
    private val files: StatementFiles,
    private val auditService: AuditService,
) {
    /** Stores the file and queues its reading. */
    @Transactional
    fun upload(command: UploadStatementCommand): StatementImport {
        val actor = command.actor
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.STATEMENT_IMPORT,
        )
        val period = command.period
        if (period.from.isAfter(period.to) ||
            ChronoUnit.DAYS.between(period.from, period.to) >= MAX_DAYS
        ) {
            invalid(
                PaymentErrors.STATEMENT_PERIOD_INVALID,
                "A statement covers 1 to $MAX_DAYS days, the first not after the last.",
            )
        }
        val account =
            accounts.find(actor.organisationId, command.settlementAccountId)
                ?: throw ResourceNotFoundException()
        if (account.status != SettlementAccountStatus.APPROVED) {
            conflict(PaymentErrors.SETTLEMENT_NOT_APPROVED, "The settlement account is not in use.")
        }
        val profileId =
            account.settings.statementProfileId
                ?: conflict(
                    PaymentErrors.STATEMENT_PROFILE_MISSING,
                    "The settlement account has no statement profile.",
                )
        val digest = digest(command.content)
        if (statements.isKnown(actor.organisationId, account.id, digest)) duplicate(null)
        val storedObjectId = files.store(actor, command.content)
        val import =
            try {
                statements.insert(
                    actor.organisationId,
                    NewStatementImport(account.id, profileId, storedObjectId, digest, period),
                    actor.actorId,
                )
            } catch (ex: DuplicateKeyException) {
                duplicate(ex)
            }
        files.uploaded(import)
        auditService.record(
            PaymentAuditCommands.statement(
                PaymentAuditActions.STATEMENT_IMPORT,
                actor.actorId,
                account,
                import,
            ),
        )
        return import
    }

    private fun duplicate(cause: Throwable?): Nothing =
        throw ConflictException(
            code = PaymentErrors.STATEMENT_DUPLICATE,
            safeDetail = "This file was already imported for the settlement account.",
            cause = cause,
        )

    private fun digest(content: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))

    private companion object {
        const val MAX_DAYS = 366L
    }
}
