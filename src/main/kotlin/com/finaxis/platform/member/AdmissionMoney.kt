package com.finaxis.platform.member

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An admission whose posted entrance fee is paid out of what the applicant paid in before it. */
data class AdmissionPaid(
    val organisationId: UUID,
    /** Who admitted the member. */
    val actorId: UUID,
    val memberId: UUID,
    val homeBranchId: UUID,
    /** The name [com.finaxis.platform.common.payments.ObligationProvider] knows the fee by. */
    val feeReference: String,
    val fee: BigDecimal,
    val currencyCode: String,
    val admittedOn: LocalDate,
) {
    override fun toString(): String = "AdmissionPaid(memberId=$memberId)"
}

/**
 * What an applicant paid in before they were admitted (#583, ADR 0067 M6): the module that takes
 * payments holds it for them and implements this. Both methods run in the caller's transaction,
 * with the member locked, and check no permission: an admission is authorised by its own act.
 */
interface AdmissionMoney {
    /** Whether at least [fee] is held for [memberId] in one branch. */
    fun covers(
        organisationId: UUID,
        memberId: UUID,
        fee: BigDecimal,
    ): Boolean

    /**
     * Pays the posted fee of [admission] out of what is held, and then what the new member owes,
     * in the order of the by-laws; the rest stays held. The member is `ACTIVE` by now.
     */
    fun settle(admission: AdmissionPaid)
}
