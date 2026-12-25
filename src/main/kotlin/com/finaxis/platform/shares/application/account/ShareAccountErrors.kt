package com.finaxis.platform.shares.application.account

/** The stable refusal codes of share accounts (#554); a detail echoes no amount, name or id. */
object ShareAccountErrors {
    /** The amount is not positive or does not fit the currency (422). */
    const val AMOUNT_INVALID = "shares.amount_invalid"

    /** The source reference is blank, too long or one the module keeps for itself (422). */
    const val SOURCE_REFERENCE_INVALID = "shares.source_reference_invalid"

    /** The member may not hold more shares: not admitted, leaving or gone (409). */
    const val MEMBER_NOT_ELIGIBLE = "shares.member_not_eligible"

    /** No approved version of the product is in force on the business date (409). */
    const val PRODUCT_NOT_IN_FORCE = "shares.product_not_in_force"

    /** The account is closed (409). */
    const val ACCOUNT_CLOSED = "shares.account_closed"

    /** The member would hold more of the share capital than the law allows (422). */
    const val OWNERSHIP_CAP_EXCEEDED = "shares.ownership_cap_exceeded"

    /** Only a contribution is reversed this way (422). */
    const val NOT_REVERSIBLE = "shares.movement_not_reversible"

    /** The movement is already reversed (409). */
    const val ALREADY_REVERSED = "shares.movement_already_reversed"

    /** A reversal of the movement already awaits a decision (409). */
    const val REVERSAL_PENDING_EXISTS = "shares.reversal_pending_exists"

    /** The account no longer holds what the reversal would take back (409). */
    const val REVERSAL_EXCEEDS_BALANCE = "shares.reversal_exceeds_balance"

    /** The reversal is not pending (409). */
    const val REVERSAL_NOT_PENDING = "shares.reversal_not_pending"

    /** The person who asked may not decide it (403). */
    const val REVERSAL_SELF_DECISION = "shares.reversal_self_decision"

    /** Only the person who asked may withdraw it (403). */
    const val REVERSAL_NOT_PROPOSER = "shares.reversal_not_proposer"

    /** The reference names a payment that has been reversed. */
    const val CONTRIBUTION_REVERSED = "shares.contribution_reversed"
}
