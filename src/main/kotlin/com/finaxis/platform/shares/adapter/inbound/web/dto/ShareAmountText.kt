package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.finaxis.platform.shares.domain.ShareAmounts
import java.math.BigDecimal

/** The decimal string of an amount at the currency's minor unit. */
internal fun BigDecimal.inCurrency(currencyCode: String): String =
    ShareAmounts.atMinorUnit(this, currencyCode).toPlainString()
