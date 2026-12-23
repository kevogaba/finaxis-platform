package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.reporting.CashFlowFigures
import com.finaxis.platform.accounting.application.reporting.CashFlowSectionFigures
import com.finaxis.platform.accounting.application.reporting.ChangesInEquityFigures
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatement
import com.finaxis.platform.accounting.application.reporting.EquityRows
import com.finaxis.platform.accounting.application.reporting.StatementPeriod
import io.swagger.v3.oas.annotations.media.Schema
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val AMOUNT_EXAMPLE = "1000.000000"
private const val INFLOW_NOTE = "Functional currency; an inflow of cash is positive."
private const val CREDIT_NOTE = "Functional currency; credit positive."

/** One cash-flow line of the tenant's pack with its label in the statement's language. */
data class CashFlowLineResponse(
    val lineCode: String,
    val label: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = INFLOW_NOTE)
    val amount: String,
)

/** One section of the cash flow: every line of the pack in force, nil ones included. */
data class CashFlowSectionResponse(
    val lines: List<CashFlowLineResponse>,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = INFLOW_NOTE)
    val total: String,
)

/**
 * The indirect-method cash flow. The operating total includes the net surplus and the unrealised
 * exchange differences. Both sets of figures use the **current** classification of the accounts.
 */
data class CashFlowStatementResponse(
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    @field:Schema(
        description =
            "The first day the figures speak of: `from_date`, or the day after an opening dated " +
                "in the window; null when no day is left, as when the books opened after it.",
    )
    val coversFrom: LocalDate?,
    @field:Schema(description = "The date of the posted opening balances, if any.")
    val booksOpenedOn: LocalDate?,
    val packVersionId: UUID,
    val languageCode: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val openingCash: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netIncome: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "Earnings that came in with the opening balances, taken out of net income.",
    )
    val openedEarnings: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netSurplus: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val unrealisedExchangeDifferences: String,
    val operating: CashFlowSectionResponse,
    val investing: CashFlowSectionResponse,
    val financing: CashFlowSectionResponse,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val exchangeEffectOnCash: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netChangeInCash: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val closingCash: String,
    @field:Schema(description = "The same statement a year earlier; null unless asked for.")
    val comparative: CashFlowComparativeResponse?,
)

/** The prior-year figures of a cash flow, in the same currency, scope, pack and language. */
data class CashFlowComparativeResponse(
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val coversFrom: LocalDate?,
    val booksOpenedOn: LocalDate?,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val openingCash: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netIncome: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val openedEarnings: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netSurplus: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val unrealisedExchangeDifferences: String,
    val operating: CashFlowSectionResponse,
    val investing: CashFlowSectionResponse,
    val financing: CashFlowSectionResponse,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val exchangeEffectOnCash: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val netChangeInCash: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val closingCash: String,
)

/** The rows of one column of the changes in equity. */
data class EquityRowsResponse(
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = CREDIT_NOTE)
    val opening: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = CREDIT_NOTE)
    val surplus: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = CREDIT_NOTE)
    val yearEndClose: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = CREDIT_NOTE)
    val appropriation: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = CREDIT_NOTE)
    val otherMovements: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE, description = CREDIT_NOTE)
    val closing: String,
)

/** The column of one equity component line, with its label in the statement's language. */
data class EquityComponentResponse(
    val lineCode: String,
    val label: String,
    val rows: EquityRowsResponse,
)

/**
 * The changes in equity: a column per component line, one for the earnings not yet closed into
 * equity, and their total. Both sets of figures use the **current** classification.
 */
data class ChangesInEquityResponse(
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val coversFrom: LocalDate?,
    val booksOpenedOn: LocalDate?,
    val packVersionId: UUID,
    val languageCode: String,
    val components: List<EquityComponentResponse>,
    val unclosedEarnings: EquityRowsResponse,
    val total: EquityRowsResponse,
    @field:Schema(description = "The same statement a year earlier; null unless asked for.")
    val comparative: ChangesInEquityComparativeResponse?,
)

/** The prior-year figures of the changes in equity. */
data class ChangesInEquityComparativeResponse(
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val coversFrom: LocalDate?,
    val booksOpenedOn: LocalDate?,
    val components: List<EquityComponentResponse>,
    val unclosedEarnings: EquityRowsResponse,
    val total: EquityRowsResponse,
)

private fun BigDecimal.text() = toPlainString()

private fun CashFlowSectionFigures.toResponse() =
    CashFlowSectionResponse(
        lines = lines.map { CashFlowLineResponse(it.lineCode, it.label, it.amount.text()) },
        total = total.text(),
    )

/** The cash flow as the API shows it. */
@JvmName("toCashFlowResponse")
fun ClassifiedStatement<CashFlowFigures>.toResponse(): CashFlowStatementResponse {
    val figures = current.figures
    val dates = current.dates
    return CashFlowStatementResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        branchId = branchId,
        fiscalPeriodId = dates.fiscalPeriodId,
        fromDate = dates.fromDate,
        toDate = dates.toDate,
        coversFrom = dates.coversFrom,
        booksOpenedOn = dates.booksOpenedOn,
        packVersionId = packVersionId,
        languageCode = languageCode,
        openingCash = figures.openingCash.text(),
        netIncome = figures.netIncome.text(),
        openedEarnings = figures.openedEarnings.text(),
        netSurplus = figures.netSurplus.text(),
        unrealisedExchangeDifferences = figures.unrealisedExchangeDifferences.text(),
        operating = figures.operating.toResponse(),
        investing = figures.investing.toResponse(),
        financing = figures.financing.toResponse(),
        exchangeEffectOnCash = figures.exchangeEffectOnCash.text(),
        netChangeInCash = figures.netChangeInCash.text(),
        closingCash = figures.closingCash.text(),
        comparative = comparative?.toCashFlowComparative(),
    )
}

private fun StatementPeriod<CashFlowFigures>.toCashFlowComparative() =
    CashFlowComparativeResponse(
        fiscalPeriodId = dates.fiscalPeriodId,
        fromDate = dates.fromDate,
        toDate = dates.toDate,
        coversFrom = dates.coversFrom,
        booksOpenedOn = dates.booksOpenedOn,
        openingCash = figures.openingCash.text(),
        netIncome = figures.netIncome.text(),
        openedEarnings = figures.openedEarnings.text(),
        netSurplus = figures.netSurplus.text(),
        unrealisedExchangeDifferences = figures.unrealisedExchangeDifferences.text(),
        operating = figures.operating.toResponse(),
        investing = figures.investing.toResponse(),
        financing = figures.financing.toResponse(),
        exchangeEffectOnCash = figures.exchangeEffectOnCash.text(),
        netChangeInCash = figures.netChangeInCash.text(),
        closingCash = figures.closingCash.text(),
    )

private fun EquityRows.toResponse() =
    EquityRowsResponse(
        opening = opening.text(),
        surplus = surplus.text(),
        yearEndClose = yearEndClose.text(),
        appropriation = appropriation.text(),
        otherMovements = otherMovements.text(),
        closing = closing.text(),
    )

private fun ChangesInEquityFigures.componentResponses() =
    components.map { EquityComponentResponse(it.lineCode, it.label, it.rows.toResponse()) }

/** The changes in equity as the API shows it. */
@JvmName("toChangesInEquityResponse")
fun ClassifiedStatement<ChangesInEquityFigures>.toResponse(): ChangesInEquityResponse {
    val figures = current.figures
    val dates = current.dates
    return ChangesInEquityResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        branchId = branchId,
        fiscalPeriodId = dates.fiscalPeriodId,
        fromDate = dates.fromDate,
        toDate = dates.toDate,
        coversFrom = dates.coversFrom,
        booksOpenedOn = dates.booksOpenedOn,
        packVersionId = packVersionId,
        languageCode = languageCode,
        components = figures.componentResponses(),
        unclosedEarnings = figures.unclosedEarnings.toResponse(),
        total = figures.total.toResponse(),
        comparative =
            comparative?.let {
                ChangesInEquityComparativeResponse(
                    fiscalPeriodId = it.dates.fiscalPeriodId,
                    fromDate = it.dates.fromDate,
                    toDate = it.dates.toDate,
                    coversFrom = it.dates.coversFrom,
                    booksOpenedOn = it.dates.booksOpenedOn,
                    components = it.figures.componentResponses(),
                    unclosedEarnings = it.figures.unclosedEarnings.toResponse(),
                    total = it.figures.total.toResponse(),
                )
            },
    )
}
