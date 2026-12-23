package com.finaxis.platform.accounting.application.reporting

import java.time.LocalDate
import java.util.UUID

/**
 * One request for a cash flow or a changes in equity. The window is **either** [fiscalPeriodId]
 * **or** both of [fromDate] and [toDate]; [languageCode] defaults to the pack's.
 */
data class ClassifiedStatementQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val branchId: UUID? = null,
    val fiscalPeriodId: UUID? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    val languageCode: String? = null,
    val comparative: Boolean = false,
)

/**
 * The dates of one set of figures. [booksOpenedOn] is the date of the posted opening batch, null
 * without one. [coversFrom] is the first day the figures speak of: [fromDate], or the day after an
 * opening dated inside the window, null when no day of the window is left.
 */
data class StatementDates(
    val fiscalPeriodId: UUID?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val coversFrom: LocalDate?,
    val booksOpenedOn: LocalDate?,
)

/** One set of figures with its dates. */
data class StatementPeriod<F>(
    val dates: StatementDates,
    val figures: F,
)

/**
 * A statement read through the classifications: what it was computed under, its figures, and the
 * prior-year ones when asked for. Both sets use the **current** classifications (ADR 0061 B6).
 */
data class ClassifiedStatement<F>(
    val functionalCurrencyCode: String,
    val branchId: UUID?,
    val packVersionId: UUID,
    val languageCode: String,
    val current: StatementPeriod<F>,
    val comparative: StatementPeriod<F>?,
)
