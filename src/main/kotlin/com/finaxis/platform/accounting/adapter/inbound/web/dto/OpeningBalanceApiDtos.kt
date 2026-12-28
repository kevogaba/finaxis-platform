package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.opening.OpeningBatchProblem
import com.finaxis.platform.accounting.application.opening.OpeningLineInput
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Zero or more, at most 17 integer and 6 fractional digits: `NUMERIC(23, 6)`. */
private const val OPENING_AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** A positive rate, at most ten decimals, as the `NUMERIC(20, 10)` column stores it. */
private const val OPENING_RATE_PATTERN = "^\\d{1,10}(\\.\\d{1,10})?$"

/** Maximum lines in one batch, the limit the service enforces (`opening_batch_too_large`). */
const val OPENING_MAX_LINES = 2000

/** Maximum characters of an uploaded opening CSV (R2): 512 KiB of text. */
const val OPENING_MAX_CSV_CHARACTERS = 524_288

/** Request payload that opens a draft batch. An absent date is the business date less one day. */
data class CreateOpeningBatchRequest(
    val openingDate: LocalDate? = null,
    val description: String? = null,
)

/**
 * Request payload that amends a draft. [rowVersion] is the version the maker read; an absent date
 * or description keeps the stored one, and a blank description clears it.
 */
data class AmendOpeningBatchRequest(
    @field:NotNull
    @field:PositiveOrZero
    val rowVersion: Long? = null,
    val openingDate: LocalDate? = null,
    val description: String? = null,
)

/** One line of a batch as the maker writes it: the rate and functional amount are derived. */
data class OpeningLineRequest(
    val branchId: UUID? = null,
    @field:NotNull
    val accountId: UUID? = null,
    @field:NotNull
    @field:Pattern(regexp = "^[A-Z]{3}$")
    val currency: String? = null,
    @field:NotNull
    val side: PostingSide? = null,
    @field:NotNull
    @field:Pattern(regexp = OPENING_AMOUNT_PATTERN)
    @field:Schema(type = "string", example = "1000.00")
    val amount: String? = null,
    @field:Pattern(regexp = OPENING_RATE_PATTERN)
    @field:Schema(type = "string", example = "129.5000000000")
    val exchangeRate: String? = null,
    @field:Min(1)
    val subledgerItemCount: Int? = null,
)

/** Request payload that replaces every line of a draft. A foreign line carries its rate. */
data class ReplaceOpeningLinesRequest(
    @field:NotNull
    @field:PositiveOrZero
    val rowVersion: Long? = null,
    @field:NotNull
    @field:Size(min = 1, max = OPENING_MAX_LINES)
    val lines: List<@Valid OpeningLineRequest>? = null,
)

/**
 * Request payload that replaces a draft's lines from a CSV document (R2): the file is a JSON
 * field, not `text/csv`, because idempotency hashes a JSON body.
 */
data class ImportOpeningCsvRequest(
    @field:NotNull
    @field:PositiveOrZero
    val rowVersion: Long? = null,
    @field:NotNull
    @field:Size(min = 1, max = OPENING_MAX_CSV_CHARACTERS)
    val csv: String? = null,
)

/**
 * Request payload of an act that may carry a reason. The service owns which acts require one
 * (reject, the stranded cancellation and reversal do), records a missing one as a `DENIED` audit
 * row and bounds its length, so the field is nullable on the wire.
 */
data class OpeningBalanceReasonRequest(
    val reason: String? = null,
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

/**
 * One batch. The totals, the line count and the journals its approval posted are present on a
 * detail read; the answer of an approval or a reversal has the journals that act wrote, primary
 * first. Absent values are null.
 */
data class OpeningBatchResponse(
    val id: UUID,
    val openingDate: LocalDate,
    val description: String?,
    val functionalCurrencyCode: String,
    val status: OpeningBatchStatus,
    val statusReason: String?,
    val createdBy: UUID,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val postingRequestId: UUID?,
    val reversedBy: UUID?,
    val reversedAt: OffsetDateTime?,
    val reversalPostingRequestId: UUID?,
    val rowVersion: Long,
    @field:Schema(type = "string", example = "1000.00", nullable = true)
    val totalDebit: String? = null,
    @field:Schema(type = "string", example = "1000.00", nullable = true)
    val totalCredit: String? = null,
    val lineCount: Long? = null,
    val journals: List<PostedJournalResponse>? = null,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Whether a batch can be submitted or approved now, and what stands in the way. */
data class OpeningBatchReadinessResponse(
    val ready: Boolean,
    val problems: List<OpeningBatchProblemResponse>,
)

/** One refusal the act would answer with; `line_number` when it is about one line. */
data class OpeningBatchProblemResponse(
    @field:Schema(example = "accounting.opening_batch_unbalanced")
    val code: String,
    val detail: String,
    val lineNumber: Int?,
)

/** One line of a batch, with its derived rate and functional amount. */
data class OpeningLineResponse(
    val lineNumber: Int,
    val branchId: UUID?,
    val accountId: UUID,
    val currency: String,
    val side: PostingSide,
    @field:Schema(type = "string", example = "1000.00")
    val amount: String,
    @field:Schema(type = "string", example = "1.0000000000")
    val exchangeRate: String,
    @field:Schema(type = "string", example = "1000.00")
    val functionalAmount: String,
    val subledgerItemCount: Int?,
    val accountCode: String,
    @field:Schema(description = "The account's present name.")
    val accountName: String,
)

/** Projects a batch onto its public representation, with the totals or journals when given. */
fun OpeningBatch.toResponse(
    lineCount: Long? = null,
    totalDebit: BigDecimal? = null,
    totalCredit: BigDecimal? = null,
    journals: List<PostedJournalResponse>? = null,
    people: Map<UUID, ActorRef>? = null,
) = OpeningBatchResponse(
    id = id,
    openingDate = openingDate,
    description = description,
    functionalCurrencyCode = functionalCurrencyCode,
    status = status,
    statusReason = statusReason,
    createdBy = createdBy,
    submittedBy = submittedBy,
    submittedAt = submittedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    decidedBy = decidedBy,
    decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    postingRequestId = postingRequestId,
    reversedBy = reversedBy,
    reversedAt = reversedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    reversalPostingRequestId = reversalPostingRequestId,
    rowVersion = rowVersion,
    totalDebit = totalDebit?.toPlainString(),
    totalCredit = totalCredit?.toPlainString(),
    lineCount = lineCount,
    journals = journals,
    people = people?.namesOf(personIds()),
)

/** Whom this record names by id. */
internal fun OpeningBatch.personIds() = listOf(createdBy, submittedBy, decidedBy, reversedBy)

/** Projects a stored line onto its public representation. */
fun OpeningLine.toResponse(accounts: Map<UUID, GlAccountName>) =
    OpeningLineResponse(
        lineNumber = lineNumber,
        branchId = branchId,
        accountId = accountId,
        currency = currencyCode,
        side = requireNotNull(side),
        amount = amount.toPlainString(),
        exchangeRate = functionalPerUnitRate.toPlainString(),
        functionalAmount = functionalAmount.toPlainString(),
        subledgerItemCount = subledgerItemCount,
        accountCode = accounts.getValue(accountId).code,
        accountName = accounts.getValue(accountId).name,
    )

/** The application input of a request line, numbered by its position in the request. */
fun OpeningLineRequest.toInput(lineNumber: Int): OpeningLineInput =
    OpeningLineInput(
        lineNumber = lineNumber,
        accountId = accountId,
        branchId = branchId,
        branchUnresolved = false,
        side = requireNotNull(side),
        amount = BigDecimal(requireNotNull(amount)),
        currencyCode = requireNotNull(currency),
        exchangeRate = exchangeRate?.let(::BigDecimal),
        subledgerItemCount = subledgerItemCount,
    )

/** Projects what a check found onto its public representation. */
fun List<OpeningBatchProblem>.toReadiness() =
    OpeningBatchReadinessResponse(
        ready = isEmpty(),
        problems = map { OpeningBatchProblemResponse(it.code, it.detail, it.lineNumber) },
    )
