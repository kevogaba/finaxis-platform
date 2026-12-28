package com.finaxis.platform.deposits.application.instruction

/** The stable refusal codes of standing instructions (#597); a detail echoes no value or id. */
object StandingInstructionErrors {
    /** Only a savings account the member can use takes standing instructions (409). */
    const val ACCOUNT_INVALID = "deposits.instruction_account_invalid"

    /** Where the money should go does not suit the member or what is stated (422). */
    const val TARGET_INVALID = "deposits.instruction_target_invalid"

    /** The dates or the number of retries are not admissible (422). */
    const val SCHEDULE_INVALID = "deposits.instruction_schedule_invalid"

    /** The instruction is not in the state the act needs, or has no due date left (409). */
    const val STATE_INVALID = "deposits.instruction_state_invalid"
}
