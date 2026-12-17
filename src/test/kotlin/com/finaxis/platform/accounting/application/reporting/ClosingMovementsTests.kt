package com.finaxis.platform.accounting.application.reporting

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

class ClosingMovementsTests {
    private val income = UUID.randomUUID()
    private val expense = UUID.randomUUID()
    private val asset = UUID.randomUUID()

    private fun movement(
        account: UUID,
        debit: String,
        credit: String,
    ) = AccountMovement(account, BigDecimal(debit), BigDecimal(credit))

    @Test
    fun `no closing movement leaves the movements as they were`() {
        val movements = listOf(movement(income, "0", "100"))

        assertEquals(movements, ClosingMovements.without(movements, emptyList()))
    }

    @Test
    fun `the closing lines are taken off the side they were posted on`() {
        // The projection's movements include the closing journal: income earned 100 and then
        // cleared by a closing debit of 100, expense incurred 40 and cleared by a credit of 40.
        val movements =
            listOf(
                movement(income, "100", "100"),
                movement(expense, "40", "40"),
                movement(asset, "60", "0"),
            )
        val closing = listOf(movement(income, "100", "0"), movement(expense, "0", "40"))

        val result = ClosingMovements.without(movements, closing).associateBy { it.accountId }

        assertEquals(0, BigDecimal.ZERO.compareTo(result.getValue(income).debit))
        assertEquals(0, BigDecimal("100").compareTo(result.getValue(income).credit))
        assertEquals(0, BigDecimal("40").compareTo(result.getValue(expense).debit))
        assertEquals(0, BigDecimal.ZERO.compareTo(result.getValue(expense).credit))
        assertEquals(movement(asset, "60", "0"), result.getValue(asset))
    }

    @Test
    fun `an account whose whole movement was the closing journal is dropped`() {
        val movements = listOf(movement(income, "100", "0"), movement(asset, "5", "0"))
        val closing = listOf(movement(income, "100", "0"))

        val result = ClosingMovements.without(movements, closing)

        assertEquals(listOf(asset), result.map { it.accountId })
    }
}
