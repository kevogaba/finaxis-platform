package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.account.MemberOpening
import com.finaxis.platform.shares.application.account.ShareOpeningTotal
import com.finaxis.platform.shares.application.account.StatedShareOpening
import com.finaxis.platform.shares.application.imports.ShareImportReport
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What some of the members had paid for shares. */
data class StateShareOpeningLinesRequest(
    @field:NotNull
    @field:Size(min = 1, max = 500)
    val lines: List<@Valid ShareOpeningLineRequest>?,
) {
    override fun toString(): String = "StateShareOpeningLinesRequest"
}

/** What one member had paid for one product. */
data class ShareOpeningLineRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val shareProductId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "1500.00",
        description = "In the product's currency. Zero takes the member out of the detail.",
    )
    val amount: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        type = "string",
        example = "14-02-2019",
        description = "When the member first paid, if known; not after the opening date.",
    )
    val firstPaidOn: LocalDate? = null,
) {
    override fun toString(): String = "ShareOpeningLineRequest"
}

/** The line as the service takes it. */
internal fun ShareOpeningLineRequest.toOpening() =
    MemberOpening(
        memberId = checkNotNull(memberId),
        shareProductId = checkNotNull(shareProductId),
        amount = BigDecimal(checkNotNull(amount)),
        firstPaidOn = firstPaidOn,
    )

/** What the whole detail of a batch totals. */
data class ShareOpeningTotalsResponse(
    val openingBalanceBatchId: UUID,
    @field:Schema(
        description =
            "One for each branch. The batch's `SHARE_CAPITAL` line of the branch must credit the " +
                "same amount before the batch is submitted.",
    )
    val totals: List<ShareOpeningTotalResponse>,
)

/** What a batch opens in one branch. */
data class ShareOpeningTotalResponse(
    val branchId: UUID,
    val currencyCode: String,
    @field:Schema(example = "250000.00")
    val amount: String,
    @field:Schema(description = "How many accounts the amount is spread over.")
    val accounts: Long,
)

/** The response of one total. */
internal fun ShareOpeningTotal.toResponse() =
    ShareOpeningTotalResponse(
        branchId = branchId,
        currencyCode = currencyCode,
        amount = amount.inCurrency(currencyCode),
        accounts = accounts,
    )

/** What one account opens with. */
data class ShareOpeningLineResponse(
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val shareProductId: UUID,
    val productCode: String,
    val branchId: UUID,
    @field:Schema(example = "1500.00")
    val amount: String,
    val currencyCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val firstPaidOn: LocalDate?,
) {
    override fun toString(): String = "ShareOpeningLineResponse(shareAccountId=$shareAccountId)"
}

/** The response of one line. */
internal fun StatedShareOpening.toResponse() =
    ShareOpeningLineResponse(
        shareAccountId = account.id,
        accountNumber = account.accountNumber,
        memberId = account.memberId,
        shareProductId = account.shareProductId,
        productCode = account.productCode,
        branchId = account.branchId,
        amount = amount.inCurrency(account.currencyCode),
        currencyCode = account.currencyCode,
        firstPaidOn = firstPaidOn,
    )

/** A file of what members had paid for shares. */
data class ImportShareOpeningsRequest(
    @field:NotNull
    @field:Size(min = 1, max = MAX_CSV_CHARACTERS)
    @field:Schema(
        example = "member_number,product_code,amount,first_paid_on\nM-0001,ORD,1500.00,14-02-2019",
        description = "The file's text. Its first line is exactly the header of the example.",
    )
    val csv: String?,
    @field:NotNull
    @field:Schema(description = "Whether to check the file and load nothing.")
    val checkOnly: Boolean?,
) {
    override fun toString(): String = "ImportShareOpeningsRequest(checkOnly=$checkOnly)"

    private companion object {
        const val MAX_CSV_CHARACTERS = 300_000
    }
}

/** What a file holds, and whether it was loaded. */
data class ShareImportReportResponse(
    @field:Schema(description = "Whether the file was loaded: not when only checked or at fault.")
    val loaded: Boolean,
    val rowCount: Int,
    @field:Schema(description = "All of them; `problems` lists the first 500 by row.")
    val problemCount: Int,
    val problems: List<ShareImportProblemResponse>,
    @field:Schema(
        description =
            "How many rows belong to members who would hold more of the share capital than the " +
                "law allows. A warning: such a holding is loaded, and only stops the member " +
                "from adding more. Until the last file is in, the capital is incomplete and " +
                "too many rows are listed.",
    )
    val overCapCount: Int,
    @field:Schema(description = "The first 500 of them.")
    val overCapRows: List<Int>,
    @field:Schema(description = "False when the regulatory pack states no cap.")
    val capChecked: Boolean,
    @field:Schema(
        description =
            "What the batch's whole detail totals with this file, for each branch; empty when " +
                "the file is at fault.",
    )
    val totals: List<ShareOpeningTotalResponse>,
)

/** A row at fault; the header is row 1. It never carries the cell. */
data class ShareImportProblemResponse(
    val row: Int,
    @field:Schema(example = "member_unknown")
    val code: String,
)

private const val MAX_LISTED_ROWS = 500

/** The response of a report. */
internal fun ShareImportReport.toResponse() =
    ShareImportReportResponse(
        loaded = loaded,
        rowCount = rowCount,
        problemCount = problems.size,
        problems =
            problems.take(MAX_LISTED_ROWS).map { ShareImportProblemResponse(it.row, it.code) },
        overCapCount = overCapRows.size,
        overCapRows = overCapRows.take(MAX_LISTED_ROWS),
        capChecked = capChecked,
        totals = totals.map { it.toResponse() },
    )
