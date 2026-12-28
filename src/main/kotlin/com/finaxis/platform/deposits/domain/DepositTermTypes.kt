package com.finaxis.platform.deposits.domain

/** What becomes of a term's money when it ends; `V133`'s `chk_deposit_term_instruction`. */
enum class TermInstruction {
    /** The principal starts a new term; the interest stays on the account. */
    ROLL_PRINCIPAL,

    /** The principal and the interest start a new term. */
    ROLL_ALL,

    /** All of it moves to another savings account of the member. */
    TRANSFER,

    /** All of it is paid to the member. */
    PAY_OUT,
    ;

    /** Whether the money stays for another term. */
    val rolls: Boolean
        get() = this == ROLL_PRINCIPAL || this == ROLL_ALL
}

/** The states of a term; `V133`'s `chk_deposit_term_status`. */
enum class DepositTermStatus {
    /** Earns interest, and its money does not leave the account. */
    RUNNING,

    /** Over; its instruction could not be followed, so the money waits for the member. */
    MATURED,

    /** Over; a new term followed it. */
    ROLLED,

    /** Over; its money was moved or paid as instructed. */
    ENDED,

    /** Ended before its day, for a part of its interest. */
    ENDED_EARLY,
}
