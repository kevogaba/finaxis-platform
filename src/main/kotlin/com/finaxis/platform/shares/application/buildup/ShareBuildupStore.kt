package com.finaxis.platform.shares.application.buildup

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The least the compulsory product [shareProductId], in force, asks a member to pay. */
data class CompulsoryMinimum(
    val shareProductId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
)

/** What a member has paid on their compulsory accounts, and when they first did. */
data class PaidShares(
    val paid: BigDecimal,
    val firstPaidOn: LocalDate?,
)

/** What the build-up rule reads of the share accounts; every method is scoped to one tenant. */
interface ShareBuildupStore {
    /** The highest minimum of the compulsory products whose terms are in force on [date]. */
    fun compulsoryMinimum(
        organisationId: UUID,
        date: LocalDate,
    ): CompulsoryMinimum?

    /** What each of [memberIds] has paid; a member with no compulsory account is absent. */
    fun paidBy(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, PaidShares>
}
