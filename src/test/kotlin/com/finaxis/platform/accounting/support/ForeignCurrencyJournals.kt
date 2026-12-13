package com.finaxis.platform.accounting.support

import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Posts a two-line journal with one line in a foreign currency, for the own-currency report tests
 * (#443, ADR 0053): the foreign account's line in its own currency at a declared rate, and a
 * functional-currency counter line in the tenant's `creditAccountId` for the functional amount.
 *
 * Inserted straight through [JournalSchemaFixture], as the projection tests do, so the business
 * and posting dates and the rate are the test's choice. Both lines carry the same branch, which
 * the header's agreement key requires.
 */
class ForeignCurrencyJournals(
    private val fixture: JournalSchemaFixture,
) {
    /**
     * One journal: [amount] of [currency] on [account] at [rate], the counter in functional.
     * [functionalAmount] overrides the converted amount, as a rate that cannot be written exactly
     * does.
     */
    @Suppress("LongParameterList")
    fun post(
        tenant: JournalSchemaFixture.Tenant,
        account: UUID,
        amount: String,
        rate: String,
        businessDate: LocalDate,
        postingDate: LocalDate = businessDate,
        direction: String = "DEBIT",
        branchId: UUID? = tenant.branchId,
        currency: String = "USD",
        functionalAmount: String? = null,
    ) {
        val foreign = BigDecimal(amount)
        val functional =
            functionalAmount?.let { BigDecimal(it) }
                ?: foreign.multiply(BigDecimal(rate)).setScale(SCALE)
        val opposite = if (direction == "DEBIT") "CREDIT" else "DEBIT"
        fixture.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = functional,
                    totalCredit = functional,
                    branchId = branchId,
                    businessDate = businessDate,
                    postingDate = postingDate,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = account,
                direction = direction,
                amount = foreign,
                functionalAmount = functional,
                exchangeRate = BigDecimal(rate),
                postingDate = postingDate,
                branchId = branchId,
                currencyCode = currency,
            )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = opposite,
                amount = functional,
                postingDate = postingDate,
                branchId = branchId,
            )
        }
    }

    private companion object {
        const val SCALE = 6
    }
}
