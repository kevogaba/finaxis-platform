package com.finaxis.platform.deposits.domain

import java.time.LocalDate
import java.time.Period

/** How much an instruction moves; `V134`'s `chk_standing_instruction_kind`. */
enum class InstructionKind {
    /** The same amount each time. */
    FIXED_AMOUNT,

    /** All that is above the amount, which stays in the account. */
    SWEEP_ABOVE,
}

/** Where an instruction's money goes; `V134`'s `chk_standing_instruction_target`. */
enum class InstructionTargetType {
    /** Another account of the member's own. */
    DEPOSIT_ACCOUNT,

    /** What the member owes. */
    OBLIGATION,

    /** The member. */
    PAYOUT,
}

/** How often an instruction is carried out; `V134`'s `chk_standing_instruction_frequency`. */
enum class InstructionFrequency(
    private val step: Period,
) {
    /** Every seven days. */
    WEEKLY(Period.ofWeeks(1)),

    /** Each month. */
    MONTHLY(Period.ofMonths(1)),

    /** Every third month. */
    QUARTERLY(Period.parse("P3M")),

    /** Each year. */
    YEARLY(Period.ofYears(1)),
    ;

    /**
     * The first due date after [day] of an instruction that starts on [startsOn]. Each is counted
     * from the start, so one of the 31st falls on the last day of a shorter month and returns.
     */
    fun nextAfter(
        startsOn: LocalDate,
        day: LocalDate,
    ): LocalDate =
        generateSequence(0) { it + 1 }
            .map { startsOn.plus(step.multipliedBy(it)) }
            .first { it > day }
}

/** The states of an instruction; `V134`'s `chk_standing_instruction_status`. */
enum class InstructionStatus {
    /** Carried out on each due date. */
    ACTIVE,

    /** Not carried out until it is resumed. */
    PAUSED,

    /** Over, for good. */
    ENDED,
}

/** What became of one due date; `V134`'s `chk_standing_instruction_run_status`. */
enum class InstructionRunStatus {
    /** It was refused and is tried again tomorrow. */
    RETRYING,

    /** The money moved. */
    DONE,

    /** It was refused for the last time, or the instruction was stopped. */
    FAILED,

    /** Nothing was above the amount to keep, or nothing was owed. */
    NOTHING_DUE,
}
