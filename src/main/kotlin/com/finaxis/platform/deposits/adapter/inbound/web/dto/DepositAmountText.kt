package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.finaxis.platform.deposits.domain.DepositAmounts
import java.math.BigDecimal

/** The decimal string of an amount at the currency's minor unit. */
internal fun BigDecimal.inCurrency(currencyCode: String): String =
    DepositAmounts.atMinorUnit(this, currencyCode).toPlainString()

/** The decimal string of a percentage, without trailing zeros. */
internal fun BigDecimal.asPercent(): String = stripTrailingZeros().toPlainString()

/** A decimal string of the stored `NUMERIC(23, 6)`; the service bounds it to the currency. */
internal const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** A decimal string of a percentage; the service bounds it. */
internal const val PERCENT_PATTERN = "^\\d{1,3}(\\.\\d{1,6})?$"
