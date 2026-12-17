package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.domain.ManualJournalLine
import java.math.BigDecimal

/**
 * The lines of a request, numbered from 1 by position. Side, account, amount and currency shapes
 * are the annotations'; the amount, rate and functional amount are parsed from their validated
 * plain-decimal strings, unrounded.
 */
fun List<ManualJournalLineRequest>.toLines(): List<ManualJournalLine> =
    mapIndexed { index, line ->
        ManualJournalLine(
            lineNumber = index + 1,
            accountId = requireNotNull(line.accountId),
            side = requireNotNull(line.side),
            amount = BigDecimal(requireNotNull(line.amount)),
            currencyCode = requireNotNull(line.currencyCode),
            narrative = line.narrative,
            functionalPerUnitRate = line.functionalPerUnitRate?.let(::BigDecimal),
            functionalAmount = line.functionalAmount?.let(::BigDecimal),
            settlesAtCarrying = line.settlesAtCarrying,
        )
    }
