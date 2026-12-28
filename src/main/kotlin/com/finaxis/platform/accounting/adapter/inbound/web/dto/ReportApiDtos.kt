package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.reporting.AccountBalanceView
import com.finaxis.platform.accounting.application.reporting.AccountLedgerPage
import com.finaxis.platform.accounting.application.reporting.AccountRollup
import com.finaxis.platform.accounting.application.reporting.FinancialStatementLine
import com.finaxis.platform.accounting.application.reporting.FinancialStatementSectionView
import com.finaxis.platform.accounting.application.reporting.IncomeStatement
import com.finaxis.platform.accounting.application.reporting.LedgerMovement
import com.finaxis.platform.accounting.application.reporting.TrialBalance
import com.finaxis.platform.accounting.application.reporting.TrialBalanceLine
import com.finaxis.platform.accounting.domain.AccountClass
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

private const val AMOUNT_EXAMPLE = "1000.000000"

private const val SIGNED_NOTE = "Signed: debit positive, credit negative."
private const val FUNCTIONAL_NOTE = "In the functional currency."

internal const val BOOKS_OPENED_NOTE =
    "The date of the posted opening balances; null when there are none."
private const val COVERS_FROM_NOTE =
    "The first day of the window the books cover; null when they opened at or after its end."
private const val PRESENTED_NOTE =
    "As the statement presents it: a liability, equity or income account reads positive when " +
        "its balance is a credit."

/**
 * One account of a trial balance. Every amount is a plain decimal string in the tenant's
 * functional currency, exactly as computed and never rescaled, except the `account_currency_*`
 * ones, which are the same figures in the account's own currency (equal to the functional ones for
 * a functional-currency account); [openingSigned] and [closingSigned] are signed (debit positive),
 * the movements and the closing columns are not.
 */
data class TrialBalanceLineResponse(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val accountClass: AccountClass,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "$FUNCTIONAL_NOTE $SIGNED_NOTE",
    )
    val openingSigned: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val debitMovement: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val creditMovement: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "$FUNCTIONAL_NOTE $SIGNED_NOTE",
    )
    val closingSigned: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val closingDebit: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val closingCredit: String,
    @field:Schema(description = "The account's own currency.", example = "USD")
    val accountCurrencyCode: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The opening balance in the account's own currency. $SIGNED_NOTE",
    )
    val accountCurrencyOpeningSigned: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The debit movement in the account's own currency.",
    )
    val accountCurrencyDebitMovement: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The credit movement in the account's own currency.",
    )
    val accountCurrencyCreditMovement: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The closing balance in the account's own currency. $SIGNED_NOTE",
    )
    val accountCurrencyClosingSigned: String,
)

/** A trial balance over one window, proven balanced before it is returned. */
data class TrialBalanceResponse(
    @field:Schema(
        description = "The tenant's functional currency: the currency of the totals.",
        example = "KES",
    )
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val lines: List<TrialBalanceLineResponse>,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val totalDebit: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val totalCredit: String,
    @field:Schema(description = "Always true: an unbalanced ledger is refused, never reported.")
    val balanced: Boolean,
)

/**
 * One line of an account's ledger, with the running balance after it. [debit], [credit] and
 * [runningBalanceSigned] are in the tenant's functional currency; the `account_currency_*` fields
 * are the same line in the account's own currency, equal to them for a functional-currency
 * account.
 */
data class LedgerMovementResponse(
    val lineId: UUID,
    val journalEntryId: UUID,
    @field:Schema(description = "The gapless entry number, a decimal string.", example = "42")
    val entryNumber: String,
    val entryType: String,
    val postingDate: LocalDate,
    val branchId: UUID?,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val debit: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val credit: String,
    val narrative: String?,
    val sourceModule: String,
    val subledgerReference: String?,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "$FUNCTIONAL_NOTE $SIGNED_NOTE",
    )
    val runningBalanceSigned: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The line's amount in the account's own currency when a debit, else 0.",
    )
    val accountCurrencyDebit: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The line's amount in the account's own currency when a credit, else 0.",
    )
    val accountCurrencyCredit: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description =
            "The running balance after this line in the account's own currency. $SIGNED_NOTE",
    )
    val accountCurrencyRunningBalanceSigned: String,
)

/**
 * One page of an account's ledger. [nextCursor] is an opaque, sealed token bound to the caller,
 * the account, the branch and the window: send it back, unchanged, with the same filters. The
 * balances a walk carries are sealed inside it and never supplied by a client.
 */
data class AccountLedgerPageResponse(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val accountClass: AccountClass,
    val branchId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    @field:Schema(
        description = "The tenant's functional currency, of every amount not `account_currency_*`.",
        example = "KES",
    )
    val functionalCurrencyCode: String,
    @field:Schema(description = "The account's own currency.", example = "USD")
    val accountCurrencyCode: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description =
            "The functional balance before the window's first line. $SIGNED_NOTE",
    )
    val openingSigned: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description =
            "The balance before the window's first line in the account's own currency. " +
                SIGNED_NOTE,
    )
    val accountCurrencyOpeningSigned: String,
    val movements: List<LedgerMovementResponse>,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The functional balance after this page's last line. $SIGNED_NOTE",
    )
    val closingSigned: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description =
            "The balance after this page's last line in the account's own currency. " +
                SIGNED_NOTE,
    )
    val accountCurrencyClosingSigned: String,
    val nextCursor: String?,
)

/** One node of the chart roll-up: its own movement and its whole subtree's. */
data class AccountRollupNodeResponse(
    val accountId: UUID,
    val accountCode: String,
    val accountName: String,
    val accountClass: AccountClass,
    val parentAccountId: UUID?,
    val depth: Int,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = SIGNED_NOTE)
    val ownSigned: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = SIGNED_NOTE)
    val subtreeSigned: String,
)

/**
 * The chart roll-up: the nodes beneath the root (or the whole chart) in code order, each with its
 * depth. A report of one document, sized by the tenant's chart, which is itself listed by a
 * paginated route.
 */
data class AccountRollupResponse(
    @field:Schema(description = "The tenant's functional currency.", example = "KES")
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val items: List<AccountRollupNodeResponse>,
)

/** One account's line in an income-statement section, in the functional currency. */
data class FinancialStatementLineResponse(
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
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = PRESENTED_NOTE)
    val amount: String,
)

/** One section of an income statement: its lines and their total. */
data class FinancialStatementSectionResponse(
    val section: String,
    val lines: List<FinancialStatementLineResponse>,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = FUNCTIONAL_NOTE)
    val total: String,
)

/** An income statement over one window. */
data class IncomeStatementResponse(
    @field:Schema(description = "The tenant's functional currency.", example = "KES")
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val income: FinancialStatementSectionResponse,
    val expenses: FinancialStatementSectionResponse,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netIncome: String,
    @field:Schema(description = BOOKS_OPENED_NOTE)
    val booksOpenedOn: LocalDate?,
    @field:Schema(description = COVERS_FROM_NOTE)
    val coversFrom: LocalDate?,
    @field:Schema(description = "The same statement a year earlier; null unless asked for.")
    val comparative: IncomeStatementComparativeResponse?,
)

/** The prior-year figures of an income statement; its dates are derived, so it names no period. */
data class IncomeStatementComparativeResponse(
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val income: FinancialStatementSectionResponse,
    val expenses: FinancialStatementSectionResponse,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netIncome: String,
    @field:Schema(description = COVERS_FROM_NOTE)
    val coversFrom: LocalDate?,
)

/** The trial balance as the API shows it, field by field. */
fun TrialBalance.toResponse() =
    TrialBalanceResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        branchId = branchId,
        fiscalPeriodId = fiscalPeriodId,
        fromDate = fromDate,
        toDate = toDate,
        lines = lines.map { it.toResponse() },
        totalDebit = totalDebit.toPlainString(),
        totalCredit = totalCredit.toPlainString(),
        balanced = balanced,
    )

private fun TrialBalanceLine.toResponse() =
    TrialBalanceLineResponse(
        accountId = accountId,
        accountCode = accountCode,
        accountName = accountName,
        accountClass = accountClass,
        openingSigned = openingSigned.toPlainString(),
        debitMovement = debitMovement.toPlainString(),
        creditMovement = creditMovement.toPlainString(),
        closingSigned = closingSigned.toPlainString(),
        closingDebit = closingDebit.toPlainString(),
        closingCredit = closingCredit.toPlainString(),
        accountCurrencyCode = accountCurrencyCode,
        accountCurrencyOpeningSigned = accountCurrencyOpeningSigned.toPlainString(),
        accountCurrencyDebitMovement = accountCurrencyDebitMovement.toPlainString(),
        accountCurrencyCreditMovement = accountCurrencyCreditMovement.toPlainString(),
        accountCurrencyClosingSigned = accountCurrencyClosingSigned.toPlainString(),
    )

/** The ledger page as the API shows it, field by field. */
fun AccountLedgerPage.toResponse() =
    AccountLedgerPageResponse(
        accountId = account.accountId,
        accountCode = account.accountCode,
        accountName = account.accountName,
        accountClass = account.accountClass,
        branchId = branchId,
        fromDate = fromDate,
        toDate = toDate,
        functionalCurrencyCode = functionalCurrencyCode,
        accountCurrencyCode = account.currencyCode,
        openingSigned = openingSigned.toPlainString(),
        accountCurrencyOpeningSigned = accountCurrencyOpeningSigned.toPlainString(),
        movements = movements.map { it.toResponse() },
        closingSigned = closingSigned.toPlainString(),
        accountCurrencyClosingSigned = accountCurrencyClosingSigned.toPlainString(),
        nextCursor = nextCursor,
    )

private fun LedgerMovement.toResponse() =
    LedgerMovementResponse(
        lineId = lineId,
        journalEntryId = journalEntryId,
        entryNumber = entryNumber.toString(),
        entryType = entryType,
        postingDate = postingDate,
        branchId = branchId,
        debit = debit.toPlainString(),
        credit = credit.toPlainString(),
        narrative = narrative,
        sourceModule = sourceModule,
        subledgerReference = subledgerReference,
        runningBalanceSigned = runningBalanceSigned.toPlainString(),
        accountCurrencyDebit = accountCurrencyDebit.toPlainString(),
        accountCurrencyCredit = accountCurrencyCredit.toPlainString(),
        accountCurrencyRunningBalanceSigned =
            accountCurrencyRunningBalanceSigned.toPlainString(),
    )

/** The roll-up as the API shows it, field by field. */
fun AccountRollup.toResponse() =
    AccountRollupResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        branchId = branchId,
        fiscalPeriodId = fiscalPeriodId,
        fromDate = fromDate,
        toDate = toDate,
        items =
            nodes.map {
                AccountRollupNodeResponse(
                    accountId = it.accountId,
                    accountCode = it.accountCode,
                    accountName = it.accountName,
                    accountClass = it.accountClass,
                    parentAccountId = it.parentAccountId,
                    depth = it.depth,
                    ownSigned = it.ownSigned.toPlainString(),
                    subtreeSigned = it.subtreeSigned.toPlainString(),
                )
            },
    )

private fun FinancialStatementSectionView.toResponse() =
    FinancialStatementSectionResponse(
        section = section.name,
        lines = lines.map { it.toResponse() },
        total = total.toPlainString(),
    )

private fun FinancialStatementLine.toResponse() =
    FinancialStatementLineResponse(
        accountId = accountId,
        accountCode = accountCode,
        accountName = accountName,
        accountClass = accountClass,
        parentAccountId = parentAccountId,
        depth = depth,
        signedAmount = signedAmount.toPlainString(),
        amount = amount.toPlainString(),
    )

/** The income statement as the API shows it, field by field. */
fun IncomeStatement.toResponse() =
    IncomeStatementResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        branchId = branchId,
        fiscalPeriodId = fiscalPeriodId,
        fromDate = fromDate,
        toDate = toDate,
        income = income.toResponse(),
        expenses = expenses.toResponse(),
        netIncome = netIncome.toPlainString(),
        booksOpenedOn = booksOpenedOn,
        coversFrom = coversFrom,
        comparative =
            comparative?.let {
                IncomeStatementComparativeResponse(
                    fiscalPeriodId = it.fiscalPeriodId,
                    fromDate = it.fromDate,
                    toDate = it.toDate,
                    income = it.income.toResponse(),
                    expenses = it.expenses.toResponse(),
                    netIncome = it.netIncome.toPlainString(),
                    coversFrom = it.coversFrom,
                )
            },
    )

/**
 * One account's balance as of the tenant's business date, in the functional currency and in the
 * account's own (ADR 0053). For a functional-currency account the two figures are equal.
 */
data class AccountBalanceResponse(
    val accountId: UUID,
    val branchId: UUID?,
    val asOfDate: LocalDate,
    @field:Schema(
        description = "The tenant's functional currency, of `balance_signed`.",
        example = "KES",
    )
    val functionalCurrencyCode: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "$FUNCTIONAL_NOTE $SIGNED_NOTE",
    )
    val balanceSigned: String,
    @field:Schema(description = "The account's own currency.", example = "USD")
    val accountCurrencyCode: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "The balance in the account's own currency. $SIGNED_NOTE",
    )
    val accountCurrencyBalanceSigned: String,
)

/** The account balance as the API shows it, field by field. */
fun AccountBalanceView.toResponse() =
    AccountBalanceResponse(
        accountId = accountId,
        branchId = branchId,
        asOfDate = asOfDate,
        functionalCurrencyCode = functionalCurrencyCode,
        balanceSigned = balanceSigned.toPlainString(),
        accountCurrencyCode = accountCurrencyCode,
        accountCurrencyBalanceSigned = accountCurrencyBalanceSigned.toPlainString(),
    )
