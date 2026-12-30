package com.finaxis.platform.deposits.domain

import java.math.BigDecimal

/** Why money of an account may not leave it; `V128`'s `chk_deposit_hold_kind`. */
enum class DepositHoldKind {
    /** It secures the member's own loan. */
    LOAN_COLLATERAL,

    /** It secures the loan of someone the member guarantees. */
    GUARANTEE_LIEN,

    /** It was credited before it cleared. Nothing places one: see ADR 0068 N9. */
    UNCLEARED,

    /** A court or an authority ordered it held. */
    LEGAL,
}

/** The states of a hold; `V128`'s `chk_deposit_hold_status`. */
enum class DepositHoldStatus {
    /** The money may not leave the account. */
    ACTIVE,

    /** The money is free again. */
    RELEASED,

    /** The money paid what it secured. */
    OFFSET,
}

/** What the `ACTIVE` holds of an account keep in it. The string form holds no amount. */
data class HeldMoney(
    /** What the member pledged, which is never more than the account held. */
    val pledged: BigDecimal,
    /** What legal orders name, which may be more than there is. */
    val ordered: BigDecimal,
) {
    /** Everything held. */
    val total: BigDecimal = pledged + ordered

    override fun toString(): String = "HeldMoney(redacted)"

    /** The account nothing is held of. */
    companion object {
        /** Nothing is held. */
        val NONE = HeldMoney(BigDecimal.ZERO, BigDecimal.ZERO)
    }
}
