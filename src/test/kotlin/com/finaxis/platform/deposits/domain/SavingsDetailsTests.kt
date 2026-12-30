package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What may be stated about an account beyond its product, and what a request does to it (#588). */
class SavingsDetailsTests {
    @Test
    fun `only a children's account names a child, and it must`() {
        val child = DepositAccountDetails(beneficiary = DepositBeneficiary("Asha", TODAY))
        assertNull(problem(DepositProductType.CHILDREN, child))
        assertNotNull(problem(DepositProductType.CHILDREN, DepositAccountDetails()))
        assertNotNull(problem(DepositProductType.ORDINARY, child))
        listOf(
            DepositBeneficiary(" ", TODAY),
            DepositBeneficiary("x".repeat(101), TODAY),
            DepositBeneficiary("Asha", TODAY.plusDays(1)),
        ).forEach {
            assertNotNull(
                problem(DepositProductType.CHILDREN, DepositAccountDetails(beneficiary = it)),
            )
        }
    }

    @Test
    fun `only a target account has a target, of money and after today`() {
        fun target(
            amount: String,
            on: LocalDate = TODAY.plusDays(1),
        ) = DepositAccountDetails(target = DepositTarget(BigDecimal(amount), on))
        assertNull(problem(DepositProductType.TARGET, target("5000.50")))
        assertNull(problem(DepositProductType.TARGET, DepositAccountDetails()))
        assertNotNull(problem(DepositProductType.HOLIDAY, target("5000")))
        listOf(target("0"), target("1.001"), target("5000", TODAY)).forEach {
            assertNotNull(problem(DepositProductType.TARGET, it))
        }
    }

    @Test
    fun `a name is short, and member deposits have none`() {
        assertNull(problem(DepositProductType.ORDINARY, DepositAccountDetails(name = "Fees")))
        listOf("", "  ", "x".repeat(101)).forEach {
            assertNotNull(problem(DepositProductType.ORDINARY, DepositAccountDetails(name = it)))
        }
        val named = DepositAccountDetails(name = "Fees")
        assertNotNull(
            BosaPolicy.problemWithDetails(DepositProductType.MEMBER_DEPOSIT, named, "KES", TODAY),
        )
    }

    @Test
    fun `what a person typed is in no string form`() {
        val details =
            DepositAccountDetails(
                "Fees",
                DepositBeneficiary("Asha", TODAY),
                DepositTarget(BigDecimal("777"), TODAY),
            )
        listOf(details, details.beneficiary, details.target).forEach { typed ->
            listOf("Fees", "Asha", "777").forEach { assertEquals(false, it in "$typed", "$typed") }
        }
    }

    @Test
    fun `an account is frozen and released, and a closed one is neither`() {
        val moves =
            DepositRequestKind.entries.associateWith { kind ->
                DepositAccountStatus.entries.mapNotNull { from ->
                    kind.moves(from)?.let { from to it }
                }
            }
        assertEquals(
            listOf(
                DepositAccountStatus.OPEN to DepositAccountStatus.FROZEN,
                DepositAccountStatus.DORMANT to DepositAccountStatus.FROZEN,
            ),
            moves[DepositRequestKind.FREEZE],
        )
        assertEquals(
            listOf(DepositAccountStatus.FROZEN to DepositAccountStatus.OPEN),
            moves[DepositRequestKind.UNFREEZE],
        )
        assertEquals(emptyList(), moves[DepositRequestKind.REACTIVATE])
        assertEquals(emptyList(), moves[DepositRequestKind.END_TERM])
    }

    private fun problem(
        type: DepositProductType,
        details: DepositAccountDetails,
    ): String? = SavingsPolicy.problemWithDetails(type, details, "KES", TODAY)

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2093, 6, 1)
    }
}
