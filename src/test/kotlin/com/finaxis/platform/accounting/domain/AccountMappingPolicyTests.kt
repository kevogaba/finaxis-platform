package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * [AccountMappingPolicy]: what a role may be mapped to, and how a rule's role legs resolve (#518,
 * ADR 0061 D2, A6). Each refusal is pinned by its code, and the refusal's detail is checked not to
 * carry the account, so a log line or a 422 body never names a balance-bearing account.
 */
class AccountMappingPolicyTests {
    @Test
    fun `a postable active account of an admitted class is mappable`() {
        AccountMappingPolicy.requireMappable(AccountRole.CASH, account(AccountClass.ASSET))
        AccountMappingPolicy.requireMappable(
            AccountRole.SETTLEMENT,
            account(AccountClass.LIABILITY),
        )
    }

    @Test
    fun `an account of a class the role does not admit is refused, naming the role`() {
        val refused =
            assertFailsWith<InvalidOperationException> {
                AccountMappingPolicy.requireMappable(
                    AccountRole.CASH,
                    account(AccountClass.INCOME),
                )
            }
        assertEquals(AccountMappingPolicy.MAPPING_ACCOUNT_INVALID, refused.code)
        assertEquals(true, refused.safeDetail.contains("CASH"))
    }

    @Test
    fun `a missing, inactive or header account is refused`() {
        listOf(
            null,
            account(AccountClass.ASSET, status = GlAccountStatus.INACTIVE),
            account(AccountClass.ASSET, status = GlAccountStatus.DRAFT),
            account(AccountClass.ASSET, usage = AccountUsage.HEADER),
        ).forEach { candidate ->
            assertFailsWith<InvalidOperationException> {
                AccountMappingPolicy.requireMappable(AccountRole.CASH, candidate)
            }
        }
    }

    @Test
    fun `a role that asks for a designation takes that account and no other`() {
        val role = AccountRole.PAYOUTS_CLEARING
        AccountMappingPolicy.requireMappable(
            role,
            account(AccountClass.LIABILITY, designation = GlAccountDesignation.PAYOUTS_CLEARING),
        )
        listOf(null, GlAccountDesignation.RECEIPTS_CLEARING).forEach { designation ->
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    AccountMappingPolicy.requireMappable(
                        role,
                        account(AccountClass.LIABILITY, designation = designation),
                    )
                }
            assertEquals(AccountMappingPolicy.MAPPING_ACCOUNT_INVALID, refusal.code)
        }
    }

    @Test
    fun `a designated account is never a role's`() {
        assertFailsWith<InvalidOperationException> {
            AccountMappingPolicy.requireMappable(
                AccountRole.CASH,
                account(AccountClass.ASSET, designation = GlAccountDesignation.FX_ROUNDING),
            )
        }
    }

    @Test
    fun `a control account is mappable only to a role that admits one`() {
        val control = account(AccountClass.ASSET, isControlAccount = true)

        AccountMappingPolicy.requireMappable(AccountRole.PRINCIPAL, control)
        AccountMappingPolicy.requireMappable(AccountRole.CASH, control)
        assertFailsWith<InvalidOperationException> {
            AccountMappingPolicy.requireMappable(AccountRole.SETTLEMENT, control)
        }
        // A non-control account is always mappable to a role that admits a control one.
        AccountMappingPolicy.requireMappable(AccountRole.PRINCIPAL, account(AccountClass.ASSET))
    }

    @Test
    fun `resolve replaces each role leg by the fixed account its mapping names`() {
        val cash = UUID.randomUUID()
        val fee = UUID.randomUUID()
        val fixed = UUID.randomUUID()
        val legs =
            listOf(
                leg(1, LegAccount.Role(AccountRole.CASH), PostingSide.DEBIT),
                leg(2, LegAccount.Fixed(fixed), PostingSide.CREDIT),
                leg(3, LegAccount.Role(AccountRole.FEES), PostingSide.CREDIT),
            )

        val resolved =
            AccountMappingPolicy.resolve(
                legs,
                mapOf(AccountRole.CASH to cash, AccountRole.FEES to fee),
            )

        assertEquals(
            listOf(LegAccount.Fixed(cash), LegAccount.Fixed(fixed), LegAccount.Fixed(fee)),
            resolved.map { it.account },
        )
        assertEquals(legs.map { it.side }, resolved.map { it.side })
        assertEquals(listOf(1, 2, 3), resolved.map { it.legNumber })
        resolved.forEach { assertNull(it.role) }
    }

    @Test
    fun `resolve names every missing role, sorted, and maps none`() {
        val legs =
            listOf(
                leg(1, LegAccount.Role(AccountRole.SETTLEMENT), PostingSide.DEBIT),
                leg(2, LegAccount.Role(AccountRole.CASH), PostingSide.CREDIT),
                leg(3, LegAccount.Role(AccountRole.FEES), PostingSide.CREDIT),
            )

        val refused =
            assertFailsWith<InvalidOperationException> {
                AccountMappingPolicy.resolve(legs, mapOf(AccountRole.FEES to UUID.randomUUID()))
            }
        assertEquals(AccountMappingPolicy.MAPPING_ROLE_MISSING, refused.code)
        assertEquals("The mapping set maps no account to: [CASH, SETTLEMENT].", refused.safeDetail)
    }

    @Test
    fun `clearing is the receipts clearing account or one without a designation`() {
        listOf(null, GlAccountDesignation.RECEIPTS_CLEARING).forEach { designation ->
            AccountMappingPolicy.requireMappable(
                AccountRole.CLEARING,
                account(AccountClass.LIABILITY, designation = designation),
            )
        }
        assertFailsWith<InvalidOperationException> {
            AccountMappingPolicy.requireMappable(
                AccountRole.CLEARING,
                account(
                    AccountClass.LIABILITY,
                    designation = GlAccountDesignation.PAYOUTS_CLEARING,
                ),
            )
        }
    }

    @Test
    fun `a rule of fixed legs resolves to itself`() {
        val legs = listOf(leg(1, LegAccount.Fixed(UUID.randomUUID()), PostingSide.DEBIT))

        assertEquals(legs, AccountMappingPolicy.resolve(legs, emptyMap()))
    }

    @Test
    fun `an unresolved role leg has no account to allocate to`() {
        val role = leg(1, LegAccount.Role(AccountRole.CASH), PostingSide.DEBIT)

        assertNull(role.fixedAccountId)
        assertIs<LegAccount.Role>(role.account)
        assertFailsWith<IllegalStateException> { role.resolvedAccountId() }
    }

    @Test
    fun `a rounding leg names a fixed account`() {
        assertFailsWith<IllegalArgumentException> {
            PostingRuleLeg(
                legNumber = 1,
                side = null,
                account = LegAccount.Role(AccountRole.CASH),
                amountSource = null,
                amountPercentage = BigDecimal(100),
                isResidual = false,
                narrative = null,
                isRounding = true,
            )
        }
    }

    private fun leg(
        number: Int,
        account: LegAccount,
        side: PostingSide,
    ) = PostingRuleLeg(
        legNumber = number,
        side = side,
        account = account,
        amountSource = "PRINCIPAL",
        amountPercentage = BigDecimal(100),
        isResidual = false,
        narrative = null,
    )

    private fun account(
        accountClass: AccountClass,
        status: GlAccountStatus = GlAccountStatus.ACTIVE,
        usage: AccountUsage = AccountUsage.POSTABLE,
        isControlAccount: Boolean = false,
        designation: GlAccountDesignation? = null,
    ) = GlAccount(
        id = UUID.randomUUID(),
        organisationId = UUID.randomUUID(),
        code = AccountCode("1010"),
        name = "Account",
        accountClass = accountClass,
        usage = usage,
        status = status,
        currencyCode = "KES",
        isControlAccount = isControlAccount,
        designation = designation,
    )
}
