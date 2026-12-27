package com.finaxis.platform.accounting

import java.time.LocalDate
import java.util.UUID

/**
 * What another module can prove about its own use of the ledger (#573, ADR 0067 D2), where no
 * sub-ledger reconciles an account: money it passes through a clearing account leaves it again. The
 * daily sweep asks every implementation for every tenant, in the read-only `REPEATABLE_READ`
 * transaction of the tenant's journal proof, so what it answers agrees with one snapshot.
 *
 * An implementation asks no permission, writes and locks nothing, and answers with a count alone:
 * the sweep reports how many, and an operator query names them.
 */
interface ModuleLedgerProof {
    /** The module, as its postings name it. */
    val sourceModule: String

    /**
     * How many of [organisationId]'s records of the business dates [from] to [to] disagree with
     * the ledger, at most [limit].
     */
    fun violations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): Int
}
