package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.application.statement.StatementLine
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementFinding
import com.finaxis.platform.payments.domain.StatementFindingCode
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchStatus
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** One thing wrong with a refused file. */
data class StatementFindingResponse(
    @field:Schema(description = "The line of the file, or the entry of a camt.053; 0 is the file.")
    val line: Int,
    val code: StatementFindingCode,
)

/** A statement import and what became of it. */
data class StatementImportResponse(
    val id: UUID,
    val settlementAccountId: UUID,
    val fileProfileId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val periodFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val periodTo: LocalDate,
    @field:Schema(description = "UPLOADED until the file was read.")
    val status: StatementImportStatus,
    @field:Schema(description = "The transactions of the file; null until it was read.")
    val lineCount: Int?,
    @field:Schema(description = "Those no earlier file had; the lines route lists them.")
    val newLineCount: Int?,
    @field:Schema(example = "125000.50", description = "As the file states it, if it does.")
    val closingBalance: String?,
    @field:Schema(description = "Why a REFUSED file was refused, at most 100.")
    val findings: List<StatementFindingResponse>,
    val uploadedBy: UUID?,
    val uploadedAt: OffsetDateTime,
    val rowVersion: Long,
)

/** One transaction as the provider states it. */
data class StatementLineResponse(
    val id: UUID,
    val lineNumber: Int,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val bookedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val valueDate: LocalDate,
    val direction: StatementDirection,
    @field:Schema(example = "1500.00")
    val amount: String,
    @field:Schema(description = "The provider's reference, in upper case.")
    val reference: String?,
    val details: String?,
    val counterparty: String?,
    @field:Schema(description = "What the payer gave as a member number; nobody checked it yet.")
    val memberNumber: String?,
    val matchStatus: StatementMatchStatus,
)

/** The import as the API shows it. */
internal fun StatementImport.toResponse() =
    StatementImportResponse(
        id = id,
        settlementAccountId = settlementAccountId,
        fileProfileId = fileProfileId,
        periodFrom = period.from,
        periodTo = period.to,
        status = status,
        lineCount = outcome?.lineCount,
        newLineCount = outcome?.newLineCount,
        closingBalance = outcome?.closingBalance?.inCurrency(currencyCode),
        findings = findings.map { it.toResponse() },
        uploadedBy = uploadedBy,
        uploadedAt = uploadedAt.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

/** What is wrong with a line of a file. */
internal fun StatementFinding.toResponse() = StatementFindingResponse(line, code)

/** The line, its amount in [currencyCode]. */
internal fun StatementLine.toResponse(currencyCode: String) =
    StatementLineResponse(
        id = id,
        lineNumber = lineNumber,
        bookedOn = bookedOn,
        valueDate = valueDate,
        direction = direction,
        amount = amount.inCurrency(currencyCode),
        reference = reference,
        details = text.details,
        counterparty = text.counterparty,
        memberNumber = text.memberNumber,
        matchStatus = matchStatus,
    )
