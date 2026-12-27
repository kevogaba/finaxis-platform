package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementProposal
import com.finaxis.platform.payments.application.settlement.SettlementSettings
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.SettlementAccountKind
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** A decimal string of the stored `NUMERIC(23, 6)`; the service bounds it to the currency. */
internal const val PAYMENT_AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** The decimal string of an amount at the currency's minor unit. */
internal fun BigDecimal.inCurrency(currencyCode: String): String =
    PaymentAmounts.atMinorUnit(this, currencyCode).toPlainString()

/** A settlement account to propose. It holds an account number, so its text form is bare. */
data class ProposeSettlementAccountRequest(
    @field:NotNull
    @field:Schema(example = "MAIN_BANK", description = "Unique in the tenant; never changes.")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Main collection account")
    val name: String?,
    @field:NotNull
    val kind: SettlementAccountKind?,
    @field:NotNull
    @field:Schema(description = "The active branch it posts in.")
    val branchId: UUID?,
    @field:NotNull
    @field:Schema(description = "An APPROVED account mapping set that maps SETTLEMENT.")
    val mappingSetId: UUID?,
    @field:Schema(description = "Your own label of the bank or provider: 1 to 40 characters.")
    val providerCode: String?,
    @field:Schema(description = "The society's own account number; it is only shown masked.")
    val accountNumber: String?,
    val statementProfileId: UUID?,
    val payoutProfileId: UUID?,
    @field:Schema(description = "Whether a statement is due each business day; default false.")
    val statementExpected: Boolean?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "50000.00")
    val floatMinimum: String?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "2000000.00")
    val floatMaximum: String?,
) {
    /** Shows the code and kind only. */
    override fun toString(): String = "ProposeSettlementAccountRequest(code=$code, kind=$kind)"
}

/** The whole settings of an approved account; what is omitted is cleared. */
data class UpdateSettlementAccountRequest(
    @field:NotNull
    @field:Schema(description = "The `row_version` as read; an older one is a 409.")
    val rowVersion: Long?,
    @field:NotNull
    val name: String?,
    val statementProfileId: UUID?,
    val payoutProfileId: UUID?,
    @field:NotNull
    val statementExpected: Boolean?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "50000.00")
    val floatMinimum: String?,
    @field:Pattern(regexp = PAYMENT_AMOUNT_PATTERN)
    @field:Schema(example = "2000000.00")
    val floatMaximum: String?,
)

/** The reason of a rejection; the service requires and bounds it. */
data class SettlementAccountReasonRequest(
    @field:Schema(description = "Why the account is rejected: 1 to 500 characters.")
    val reason: String?,
)

/** A settlement account; the float limits are decimal strings of [currencyCode]. */
data class SettlementAccountResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val kind: SettlementAccountKind,
    val status: SettlementAccountStatus,
    val branchId: UUID,
    val currencyCode: String,
    val mappingSetId: UUID,
    val glAccountId: UUID,
    val providerCode: String?,
    @field:Schema(example = "******4821")
    val accountNumberMasked: String?,
    val statementProfileId: UUID?,
    val payoutProfileId: UUID?,
    val statementExpected: Boolean,
    @field:Schema(example = "50000.00")
    val floatMinimum: String?,
    @field:Schema(example = "2000000.00")
    val floatMaximum: String?,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val closedBy: UUID?,
    val closedAt: OffsetDateTime?,
    val rowVersion: Long,
)

/** The proposal the request states. */
internal fun ProposeSettlementAccountRequest.toProposal() =
    SettlementProposal(
        code = checkNotNull(code),
        kind = checkNotNull(kind),
        branchId = checkNotNull(branchId),
        mappingSetId = checkNotNull(mappingSetId),
        providerCode = providerCode,
        accountNumber = accountNumber,
        settings =
            SettlementSettings(
                name = checkNotNull(name),
                statementProfileId = statementProfileId,
                payoutProfileId = payoutProfileId,
                statementExpected = statementExpected ?: false,
                floatMinimum = floatMinimum?.toBigDecimal(),
                floatMaximum = floatMaximum?.toBigDecimal(),
            ),
    )

/** The settings the request states. */
internal fun UpdateSettlementAccountRequest.toSettings() =
    SettlementSettings(
        name = checkNotNull(name),
        statementProfileId = statementProfileId,
        payoutProfileId = payoutProfileId,
        statementExpected = checkNotNull(statementExpected),
        floatMinimum = floatMinimum?.toBigDecimal(),
        floatMaximum = floatMaximum?.toBigDecimal(),
    )

/** The response of one settlement account. */
internal fun SettlementAccount.toResponse() =
    SettlementAccountResponse(
        id = id,
        code = code,
        name = settings.name,
        kind = kind,
        status = status,
        branchId = branchId,
        currencyCode = ledger.currencyCode,
        mappingSetId = mappingSetId,
        glAccountId = ledger.glAccountId,
        providerCode = providerCode,
        accountNumberMasked = accountNumberMasked,
        statementProfileId = settings.statementProfileId,
        payoutProfileId = settings.payoutProfileId,
        statementExpected = settings.statementExpected,
        floatMinimum = settings.floatMinimum?.inCurrency(ledger.currencyCode),
        floatMaximum = settings.floatMaximum?.inCurrency(ledger.currencyCode),
        proposedBy = proposedBy,
        proposedAt = proposedAt.atOffset(ZoneOffset.UTC),
        decidedBy = decision?.decidedBy,
        decidedAt = decision?.decidedAt?.atOffset(ZoneOffset.UTC),
        decisionReason = decision?.reason,
        selfApproved = decision?.selfApproved ?: false,
        closedBy = closing?.closedBy,
        closedAt = closing?.closedAt?.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )
