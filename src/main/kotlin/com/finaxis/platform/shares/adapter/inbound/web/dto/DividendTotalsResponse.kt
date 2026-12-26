package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.finaxis.platform.shares.application.dividend.DividendSum
import com.finaxis.platform.shares.application.query.DividendTotals
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import io.swagger.v3.oas.annotations.media.Schema

/** What some accounts come to together. */
data class DividendSumResponse(
    val accounts: Long,
    @field:Schema(example = "250000.00")
    val amount: String,
)

/** What one route paid the members. */
data class DividendRouteTotalResponse(
    val route: DividendPayoutRoute,
    val accounts: Long,
    val amount: String,
)

/** What a dividend comes to; the amounts are decimal strings of [currencyCode]. */
data class DividendTotalsResponse(
    val currencyCode: String,
    @field:Schema(description = "What the accounts that earn anything earn before tax.")
    val gross: DividendSumResponse,
    @field:Schema(
        example = "5",
        description =
            "The approval's rate, before it the regulatory pack's of the business date; null " +
                "when the pack does not state it, and the dividend can't be approved then.",
    )
    val withholdingTaxPercent: String?,
    @field:Schema(description = "Rounded account by account; null without a rate.")
    val withholdingTax: String?,
    @field:Schema(description = "What the members receive, in money or shares.")
    val afterTax: String?,
    @field:Schema(description = "Whether it first pays the shares a member is behind with.")
    val deductsShareArrears: Boolean?,
    @field:Schema(description = "What goes to those shares; null until the dividend is posted.")
    val arrearsToShares: String?,
    @field:Schema(description = "What is left for the members; null until it is posted.")
    val net: String?,
    @field:Schema(description = "What was paid out, beside unpaid shares; empty until then.")
    val paidOut: List<DividendRouteTotalResponse>,
    @field:Schema(description = "What the society still owes; null until it is posted.")
    val stillOwed: DividendSumResponse?,
)

internal fun DividendTotals.toResponse() =
    DividendTotalsResponse(
        currencyCode = currencyCode,
        gross = gross.toResponse(currencyCode),
        withholdingTaxPercent = taxPercent?.stripTrailingZeros()?.toPlainString(),
        withholdingTax = withholdingTax?.inCurrency(currencyCode),
        afterTax = afterTax?.inCurrency(currencyCode),
        deductsShareArrears = deductsShareArrears,
        arrearsToShares = arrearsToShares?.inCurrency(currencyCode),
        net = net?.inCurrency(currencyCode),
        paidOut =
            paid
                ?.byRoute
                .orEmpty()
                .toSortedMap()
                .map { (route, sum) ->
                    DividendRouteTotalResponse(
                        route,
                        sum.accounts,
                        sum.amount.inCurrency(currencyCode),
                    )
                },
        stillOwed = paid?.owed?.toResponse(currencyCode),
    )

private fun DividendSum.toResponse(currencyCode: String) =
    DividendSumResponse(accounts, amount.inCurrency(currencyCode))
