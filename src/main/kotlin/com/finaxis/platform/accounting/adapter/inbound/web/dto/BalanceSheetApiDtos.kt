package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.reporting.BalanceSheet
import com.finaxis.platform.accounting.application.reporting.FinancialStatementLine
import com.finaxis.platform.accounting.application.reporting.FinancialStatementSectionView
import com.finaxis.platform.accounting.domain.AccountClass
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

private const val AMOUNT_EXAMPLE = "1000.000000"
private const val SIGNED_NOTE = "Signed: debit positive, credit negative."
private const val FUNCTIONAL_NOTE = "In the functional currency."
private const val PRESENTED_NOTE =
    "As the statement presents it: a liability, equity or income account reads positive when " +
        "its balance is a credit."

/**
 * One account's line in a balance-sheet section. [signedAmount] and [amount] are in the
 * functional currency; the three `account_currency_*` fields are the same balance in the
 * account's own currency, **always present** and equal to the functional figures for a
 * functional-currency account (ADR 0053 decision 8).
 */
data class BalanceSheetLineResponse(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val accountClass: AccountClass,
    val parentAccountId: UUID?,
    val depth: Int,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "$FUNCTIONAL_NOTE $SIGNED_NOTE",
    )
    val signedAmount: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "$FUNCTIONAL_NOTE $PRESENTED_NOTE",
    )
    val amount: String,
    @field:Schema(description = "The account's own currency.", example = "USD")
    val accountCurrencyCode: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The balance in the account's own currency. $SIGNED_NOTE",
    )
    val accountCurrencySignedAmount: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The own-currency balance as the statement presents it. $PRESENTED_NOTE",
    )
    val accountCurrencyAmount: String,
)

/** One section of the balance sheet: its lines and their total, which is functional. */
data class BalanceSheetSectionResponse(
    val section: String,
    val lines: List<BalanceSheetLineResponse>,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val total: String,
)

/**
 * A balance sheet at one date. [currentEarnings] is the profit not yet closed into equity: a
 * year-end close moves the closed years' earnings into retained earnings.
 */
data class BalanceSheetResponse(
    @field:Schema(
        description = "The tenant's functional currency: the currency of every total.",
        example = "KES",
    )
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val asOfDate: LocalDate,
    val assets: BalanceSheetSectionResponse,
    val liabilities: BalanceSheetSectionResponse,
    val equity: BalanceSheetSectionResponse,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "Income less expense not yet closed into equity by a year-end close.",
    )
    val currentEarnings: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val totalAssets: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val totalLiabilitiesAndEquity: String,
    @field:Schema(description = "Always true: an unbalanced sheet is refused, never reported.")
    val balanced: Boolean,
    @field:Schema(description = BOOKS_OPENED_NOTE)
    val booksOpenedOn: LocalDate?,
    @field:Schema(description = "The same sheet a year earlier; null unless asked for.")
    val comparative: BalanceSheetComparativeResponse?,
)

/** The prior-year figures of a balance sheet, in the same currency and scope. */
data class BalanceSheetComparativeResponse(
    val asOfDate: LocalDate,
    val assets: BalanceSheetSectionResponse,
    val liabilities: BalanceSheetSectionResponse,
    val equity: BalanceSheetSectionResponse,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val currentEarnings: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val totalAssets: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val totalLiabilitiesAndEquity: String,
    val balanced: Boolean,
)

private fun FinancialStatementSectionView.toBalanceSheetResponse() =
    BalanceSheetSectionResponse(
        section = section.name,
        lines = lines.map { it.toBalanceSheetResponse() },
        total = total.toPlainString(),
    )

/** A balance-sheet line always carries its own-currency figures (`FinancialStatementService`). */
private fun FinancialStatementLine.toBalanceSheetResponse() =
    BalanceSheetLineResponse(
        accountId = accountId,
        accountCode = accountCode,
        accountName = accountName,
        accountClass = accountClass,
        parentAccountId = parentAccountId,
        depth = depth,
        signedAmount = signedAmount.toPlainString(),
        amount = amount.toPlainString(),
        accountCurrencyCode = checkNotNull(accountCurrencyCode) { OWN_CURRENCY_MISSING },
        accountCurrencySignedAmount =
            checkNotNull(accountCurrencySignedAmount) { OWN_CURRENCY_MISSING }.toPlainString(),
        accountCurrencyAmount =
            checkNotNull(accountCurrencyAmount) { OWN_CURRENCY_MISSING }.toPlainString(),
    )

private const val OWN_CURRENCY_MISSING = "a balance-sheet line carries its own-currency figures"

/** The balance sheet as the API shows it, field by field. */
fun BalanceSheet.toResponse() =
    BalanceSheetResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        branchId = branchId,
        asOfDate = asOfDate,
        assets = assets.toBalanceSheetResponse(),
        liabilities = liabilities.toBalanceSheetResponse(),
        equity = equity.toBalanceSheetResponse(),
        currentEarnings = currentEarnings.toPlainString(),
        totalAssets = totalAssets.toPlainString(),
        totalLiabilitiesAndEquity = totalLiabilitiesAndEquity.toPlainString(),
        balanced = balanced,
        booksOpenedOn = booksOpenedOn,
        comparative = comparative?.toComparativeResponse(),
    )

private fun BalanceSheet.toComparativeResponse() =
    BalanceSheetComparativeResponse(
        asOfDate = asOfDate,
        assets = assets.toBalanceSheetResponse(),
        liabilities = liabilities.toBalanceSheetResponse(),
        equity = equity.toBalanceSheetResponse(),
        currentEarnings = currentEarnings.toPlainString(),
        totalAssets = totalAssets.toPlainString(),
        totalLiabilitiesAndEquity = totalLiabilitiesAndEquity.toPlainString(),
        balanced = balanced,
    )
