package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.domain.MonthlyAmount
import java.math.BigDecimal
import java.util.UUID

/** An account of a member with what decides what they owe it. */
data class MemberDeposit(
    val account: DepositAccount,
    /** What the member agreed to pay each month, in date order; the last one of a day counts. */
    val agreed: List<MonthlyAmount>,
    /** All they ever contributed and did not get back; no interest and no opening balance. */
    val contributed: BigDecimal,
) {
    override fun toString(): String = "MemberDeposit(account=${account.id})"
}

/** All that one member holds, for the module's own rules; it checks no permission. */
fun interface MemberDepositReader {
    /** The accounts of each of [memberIds] as [of] answers them; who has none is absent. */
    fun ofEach(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, List<MemberDeposit>>

    /** The member's accounts of both families, the closed ones too, the oldest first. */
    fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberDeposit> = ofEach(organisationId, setOf(memberId))[memberId].orEmpty()
}
