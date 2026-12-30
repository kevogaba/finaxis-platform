package com.finaxis.platform.member

import java.util.UUID

/** How a product refers to an admitted member: their number and current home branch. */
data class RegisteredMember(
    val memberNumber: String,
    val homeBranchId: UUID,
    /** Whether their personal data was erased: nothing personal is written down for them again. */
    val erased: Boolean = false,
)

/** Reads the register for a product. It asks no permission; the product authorises its own act. */
fun interface MemberRegisterLookup {
    /** The member [memberId], or null when the tenant has none or they were never admitted. */
    fun find(
        organisationId: UUID,
        memberId: UUID,
    ): RegisteredMember?
}
