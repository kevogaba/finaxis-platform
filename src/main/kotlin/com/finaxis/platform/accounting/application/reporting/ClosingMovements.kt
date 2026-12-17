package com.finaxis.platform.accounting.application.reporting

/**
 * Removes the year-end close's own movement from a window's movement (ADR 0059 decision 9).
 *
 * The income statement and a pre-closing trial balance read the projection-backed movements, which
 * include a `CLOSING` journal's lines, and subtract exactly those lines: the projection carries no
 * entry type and none is added. Debit and credit are subtracted separately so a trial balance's
 * columns stay what they were; an account left with no movement is dropped.
 */
internal object ClosingMovements {
    /** [movements] less [closing], account by account; [closing] is a subset of [movements]. */
    fun without(
        movements: List<AccountMovement>,
        closing: List<AccountMovement>,
    ): List<AccountMovement> {
        if (closing.isEmpty()) {
            return movements
        }
        val byAccount = closing.associateBy { it.accountId }
        return movements
            .map { movement ->
                val removed = byAccount[movement.accountId] ?: return@map movement
                AccountMovement(
                    accountId = movement.accountId,
                    debit = movement.debit.subtract(removed.debit),
                    credit = movement.credit.subtract(removed.credit),
                )
            }.filterNot { it.debit.signum() == 0 && it.credit.signum() == 0 }
    }
}
