package com.finaxis.platform.accounting.application

import java.util.UUID

/** What an accountant calls a GL account: its code and its present name. */
data class GlAccountName(
    val code: String,
    val name: String,
)

/**
 * Names the accounts a record's lines point at, so a reader of the record need not read the chart.
 *
 * Whoever may read the record may read these: the caller has already authorised that read, and the
 * accounts are only those the record itself names.
 */
interface GlAccountNameLookup {
    /**
     * The code and present name of each of [accountIds] the tenant has, in one read whatever their
     * number, and none at all for an empty collection. An account is never deleted, so every
     * account of the tenant's own lines is in the answer.
     */
    fun find(
        organisationId: UUID,
        accountIds: Collection<UUID>,
    ): Map<UUID, GlAccountName>
}
