package com.finaxis.platform.lending.application.product

import java.util.UUID

/** What a loan product is called, which nobody can change. */
data class LoanProductName(
    val productId: UUID,
    val name: String,
)

/** What products are called, for a record that names only the version of their terms. */
fun interface LoanProductNames {
    /** The product of each of [versionIds] of the tenant, by version. */
    fun ofVersions(
        organisationId: UUID,
        versionIds: Set<UUID>,
    ): Map<UUID, LoanProductName>
}
