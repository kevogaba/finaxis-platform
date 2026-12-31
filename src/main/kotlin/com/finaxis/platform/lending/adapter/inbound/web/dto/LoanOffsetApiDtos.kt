package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.repayment.AskLoanOffsetCommand
import com.finaxis.platform.lending.application.repayment.LoanOffset
import com.finaxis.platform.lending.application.repayment.LoanOffsetAccount
import com.finaxis.platform.lending.application.repayment.LoanRepaymentErrors
import com.finaxis.platform.lending.application.repayment.SharesTaken
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.shares.ShareOffsetKind
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_OFFICERS = 20

/** What kind of account pays a loan. */
enum class LoanOffsetPayer {
    /** A deposit or savings account. */
    DEPOSITS,

    /** A share account. */
    SHARES,
}

/** Ask to pay a loan from an account of the borrower. */
data class AskLoanOffsetRequest(
    @field:NotNull
    val payer: LoanOffsetPayer?,
    @field:NotNull
    @field:Schema(description = "The account of the borrower that pays.")
    val accountId: UUID?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(description = "At most what clears the loan.", example = "50000.00")
    val amount: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "When the member was told. The law's notice runs from it.",
    )
    val noticeGivenOn: LocalDate?,
    @field:Schema(description = "Why, 1 to 500 characters.")
    val reason: String?,
    @field:Schema(description = "Of shares only: why the law allows it.")
    val shareOffsetKind: ShareOffsetKind? = null,
    @field:Size(max = MAX_OFFICERS)
    @field:Schema(description = "Of shares only: the officers who decided on it.")
    val approvingOfficers: Set<UUID>? = null,
) {
    override fun toString(): String = "AskLoanOffsetRequest(payer=$payer)"
}

/** What an act on an offset answers. */
data class LoanOffsetResponse(
    @field:Schema(
        description =
            "The request, which is read, rejected and withdrawn at the offsets of the paying " +
                "account's own module.",
    )
    val offsetId: UUID,
    val loanId: UUID,
    @field:Schema(description = "CLOSED once the offset cleared the loan.")
    val loanStatus: LoanStatus,
    @field:Schema(description = "The version of the loan now.")
    val loanRowVersion: Long,
)

internal fun AskLoanOffsetRequest.toCommand(loanId: UUID) =
    AskLoanOffsetCommand(
        loanId = loanId,
        account = account(),
        amount = checkNotNull(amount).toBigDecimal(),
        noticeGivenOn = checkNotNull(noticeGivenOn),
        reason = reason,
    )

private fun AskLoanOffsetRequest.account(): LoanOffsetAccount {
    val id = checkNotNull(accountId)
    if (payer == LoanOffsetPayer.SHARES) {
        val kind =
            shareOffsetKind
                ?: invalid(
                    LoanRepaymentErrors.OFFSET_INVALID,
                    "Say why the shares may pay the loan.",
                    "share_offset_kind",
                )
        return LoanOffsetAccount(id, SharesTaken(kind, approvingOfficers.orEmpty()))
    }
    if (shareOffsetKind != null || approvingOfficers != null) {
        invalid(
            LoanRepaymentErrors.OFFSET_INVALID,
            "The kind and the officers are of shares only.",
            "share_offset_kind",
        )
    }
    return LoanOffsetAccount(id)
}

internal fun LoanOffset.toResponse() =
    LoanOffsetResponse(
        offsetId = offsetId,
        loanId = loan.id,
        loanStatus = loan.status,
        loanRowVersion = loan.rowVersion,
    )
