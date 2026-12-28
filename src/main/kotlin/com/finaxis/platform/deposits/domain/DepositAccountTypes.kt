package com.finaxis.platform.deposits.domain

import java.time.LocalDate

/** The states of a deposit account; `V127`'s `chk_deposit_account_status`. */
enum class DepositAccountStatus {
    /** In use. */
    OPEN,

    /** Takes credits; nothing leaves it until a second person releases it. */
    FROZEN,

    /** A savings account its member has not used for the product's dormancy period. */
    DORMANT,

    /** Ended, empty, for good. */
    CLOSED,
}

/** What moves a deposit account; `V127`'s `chk_deposit_movement_type`. */
enum class DepositMovementType(
    /** Whether the member did it, which keeps the account from turning dormant (N10). */
    val byMember: Boolean = false,
) {
    /** Money received for the account. */
    CREDIT(byMember = true),

    /** Savings paid out to the member. */
    WITHDRAWAL(byMember = true),

    /** Money from another account. */
    TRANSFER_IN,

    /** Money to another account or to what the member owes. */
    TRANSFER_OUT(byMember = true),

    /** Interest added to the account. */
    INTEREST,

    /** A charge of the product. */
    CHARGE,

    /** Money set off against the member's loan. */
    OFFSET,

    /** The balance paid to a member who leaves. */
    REFUND,

    /** The balance given up as unclaimed. */
    UNCLAIMED,

    /** What the account held when the society moved to this system. */
    OPENING,

    /** The undoing of another movement. */
    REVERSAL,
}

/** Where a member wants the yearly interest on their BOSA deposits (ADR 0068 N6). */
enum class InterestRoute {
    /** Into the same deposits. */
    DEPOSITS,

    /** Into a savings account of theirs. */
    SAVINGS,

    /** Paid out to them. */
    CASH,

    /** Owed to them until they ask. */
    PAYABLE,
}

/** What a second person approves on an account; `V127`'s `chk_deposit_account_request_kind`. */
enum class DepositRequestKind {
    /** Let nothing leave the account. */
    FREEZE,

    /** Release a frozen account. */
    UNFREEZE,

    /** Wake a dormant account (#599). */
    REACTIVATE,

    /** End a fixed or call deposit early (#596). */
    END_TERM,

    /** Hold money of the account under a legal order. */
    PLACE_HOLD,

    /** End a legal hold. */
    RELEASE_HOLD,
    ;

    /**
     * The state an account in [from] is moved to, or null when this cannot be done to it. A hold
     * leaves the account's state as it is.
     */
    fun moves(from: DepositAccountStatus): DepositAccountStatus? =
        when (this) {
            FREEZE -> {
                DepositAccountStatus.FROZEN.takeIf {
                    from == DepositAccountStatus.OPEN || from == DepositAccountStatus.DORMANT
                }
            }

            UNFREEZE -> {
                DepositAccountStatus.OPEN.takeIf { from == DepositAccountStatus.FROZEN }
            }

            REACTIVATE, END_TERM, PLACE_HOLD, RELEASE_HOLD -> {
                null
            }
        }
}

/** The states of an account request; `V127`'s `chk_deposit_account_request_status`. */
enum class DepositRequestStatus {
    /** Awaiting a second person. */
    PENDING,

    /** Done. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Given up by the person who asked. */
    WITHDRAWN,
}

/** The child a `CHILDREN` account is for: personal data, never in a list or a log (N16). */
data class DepositBeneficiary(
    val name: String,
    val bornOn: LocalDate,
) {
    override fun toString(): String = "DepositBeneficiary(redacted)"
}

/** What a person states about one account beyond its product; typed text, so personal data. */
data class DepositAccountDetails(
    /** What the member calls the account. */
    val name: String? = null,
    val beneficiary: DepositBeneficiary? = null,
    val target: DepositTarget? = null,
) {
    override fun toString(): String = "DepositAccountDetails(redacted)"
}
