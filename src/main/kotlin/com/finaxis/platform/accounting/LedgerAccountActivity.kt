package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What one journal did to one account. [toString] shows no amount. */
data class LedgerAccountMovement(
    /** In the account's own currency, debit positive. */
    val amount: BigDecimal,
    /** The module that asked for the journal. */
    val sourceModule: String,
) {
    override fun toString(): String = "LedgerAccountMovement(sourceModule=$sourceModule)"
}

/**
 * What a product module asks of the journals on an account it books in, to compare them with a
 * statement (#579). The caller authorises the read; it learns one figure or who posted, and no
 * journal.
 */
interface LedgerAccountActivity {
    /**
     * What [journalId] did to [accountId], or null when the tenant has no such journal on that
     * account, or it was reversed or is itself a reversal.
     */
    fun movementOf(
        organisationId: UUID,
        journalId: UUID,
        accountId: UUID,
    ): LedgerAccountMovement?

    /** Everybody who posted to [accountId] after the day [after], or ever when that is null. */
    fun postersOf(
        organisationId: UUID,
        accountId: UUID,
        after: LocalDate?,
    ): Set<UUID>
}
