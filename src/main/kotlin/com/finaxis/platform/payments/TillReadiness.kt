package com.finaxis.platform.payments

import java.util.UUID

/** What is not settled at the tills of a tenant, asked before its business day ends (#574). */
interface TillReadiness {
    /** Counts what is open now; it takes no lock. */
    fun unsettled(organisationId: UUID): UnsettledTills
}

/** How many tills and vaults still need somebody before the day may end (ADR 0067 M14). */
data class UnsettledTills(
    /** Tellers' tills whose session is not closed. */
    val openTills: Int,
    /** Vaults whose session is not closed. */
    val openVaults: Int,
    /** Sessions of either kind whose excess or shortage waits for its approval. */
    val pendingVariances: Int,
    /** Tellers' tills that hold cash with nobody at them; their cash belongs in the vault. */
    val unattendedCash: Int,
) {
    /** Whether nothing waits. */
    val settled: Boolean
        get() = openTills + openVaults + pendingVariances + unattendedCash == 0
}
