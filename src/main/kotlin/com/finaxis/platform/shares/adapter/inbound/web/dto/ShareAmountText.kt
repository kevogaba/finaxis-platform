package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.finaxis.platform.shares.domain.ShareAmounts
import java.math.BigDecimal

/** The decimal string of an amount at the currency's minor unit. */
internal fun BigDecimal.inCurrency(currencyCode: String): String =
    ShareAmounts.atMinorUnit(this, currencyCode).toPlainString()

/** A decimal string of the stored `NUMERIC(23, 6)`; the service bounds it to the currency. */
internal const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"
