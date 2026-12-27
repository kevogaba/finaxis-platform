package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.reconciliation.ExceptionDetails
import com.finaxis.platform.payments.application.reconciliation.MatchableLine
import com.finaxis.platform.payments.application.reconciliation.ReconciliationException
import com.finaxis.platform.payments.application.reconciliation.ResolveException
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciledKind
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationResolution
import com.finaxis.platform.payments.domain.ReconciliationStatus
import com.finaxis.platform.payments.domain.StatementDirection
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One record of the books. */
data class ReconciledRecordRequest(
    @field:NotNull
    val kind: ReconciledKind?,
    @field:NotNull
    val recordId: UUID?,
)

/** How an exception is settled. [toString] leaves the note out. */
data class ResolveExceptionRequest(
    @field:NotNull
    val resolution: ReconciliationResolution?,
    @field:Valid
    @field:Schema(description = "What the statement line is; with MATCHED, and only with it.")
    val record: ReconciledRecordRequest?,
    @field:Schema(
        description =
            "The journal that records what the books missed; with JOURNAL_POSTED, and only with " +
                "it.",
    )
    val journalId: UUID?,
    @field:Schema(description = "How this is known, 1 to 500 characters.")
    val note: String?,
) {
    override fun toString(): String = "ResolveExceptionRequest(resolution=$resolution)"
}

/** What the statement and the books of a settlement account do not agree on. */
data class ReconciliationExceptionResponse(
    val id: UUID,
    val reason: ReconciliationReason,
    val settlementAccountId: UUID,
    @field:Schema(description = "The statement line it is about, if it is about one.")
    val statementLineId: UUID?,
    @field:Schema(description = "The kind of the record it is about, if it is about one.")
    val recordKind: ReconciledKind?,
    val recordId: UUID?,
    @field:Schema(description = "With BALANCE_DIFFERS: the statement that says otherwise.")
    val statementImportId: UUID?,
    val status: ReconciliationStatus,
    val openedOn: LocalDate,
    @field:Schema(description = "The last day to settle it, where the regulatory pack gives one.")
    val resolveBy: LocalDate?,
    @field:Schema(description = "It is escalated on the first day after this one.")
    val escalateOn: LocalDate?,
    @field:Schema(description = "The business day it was escalated.")
    val escalatedOn: LocalDate?,
    @field:Schema(description = "Null while it is open.")
    val resolution: ReconciliationResolution?,
    @field:Schema(description = "Null when what was missing came after all.")
    val resolvedBy: UUID?,
    val resolvedAt: OffsetDateTime?,
    val resolutionJournalId: UUID?,
    @field:Schema(description = "Null in the answer of the act itself; the reads show it.")
    val resolutionNote: String?,
    @field:Schema(
        description = "Whether whoever settled it had a part in what it is about.",
    )
    val independenceWaived: Boolean,
    val rowVersion: Long,
) {
    override fun toString(): String = "ReconciliationExceptionResponse(id=$id, status=$status)"
}

/** The statement line of an exception; [amount] is a decimal string. */
data class ExceptionLineResponse(
    val id: UUID,
    val statementImportId: UUID,
    val bookedOn: LocalDate,
    val valueDate: LocalDate,
    val direction: StatementDirection,
    @field:Schema(example = "1500.00")
    val amount: String,
    val reference: String?,
    val details: String?,
    val counterparty: String?,
) {
    override fun toString(): String = "ExceptionLineResponse(id=$id)"
}

/** An exception with the statement line it is about, if it is about one. */
data class ReconciliationExceptionDetailsResponse(
    val exception: ReconciliationExceptionResponse,
    val line: ExceptionLineResponse?,
)

/** The command; the service requires what the resolution needs and bounds the note. */
internal fun ResolveExceptionRequest.toCommand() =
    ResolveException(
        resolution = checkNotNull(resolution),
        record = record?.let { Reconciled(checkNotNull(it.kind), checkNotNull(it.recordId)) },
        journalId = journalId,
        note = note,
    )

internal fun ReconciliationException.toResponse() =
    ReconciliationExceptionResponse(
        id = id,
        reason = subject.reason,
        settlementAccountId = subject.settlementAccountId,
        statementLineId = subject.lineId,
        recordKind = subject.record?.kind,
        recordId = subject.record?.id,
        statementImportId = subject.importId,
        status = status,
        openedOn = openedOn,
        resolveBy = resolveBy,
        escalateOn = escalateOn,
        escalatedOn = escalatedOn,
        resolution = settlement?.resolution,
        resolvedBy = settlement?.by,
        resolvedAt = settledAt?.atOffset(ZoneOffset.UTC),
        resolutionJournalId = settlement?.journalId,
        resolutionNote = settlement?.note,
        independenceWaived = settlement?.independenceWaived ?: false,
        rowVersion = rowVersion,
    )

internal fun ExceptionDetails.toResponse() =
    ReconciliationExceptionDetailsResponse(
        exception = exception.toResponse(),
        line = line?.toResponse(),
    )

private fun MatchableLine.toResponse() =
    ExceptionLineResponse(
        id = id,
        statementImportId = importId,
        bookedOn = bookedOn,
        valueDate = valueDate,
        direction = direction,
        amount = amount.toPlainString(),
        reference = reference,
        details = text.details,
        counterparty = text.counterparty,
    )
