package com.finaxis.platform.accounting.domain

import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * ADR 0058 decisions 6 and 7 in the pure rule policy: a flagged leg names a foreign monetary
 * account and needs the tenant's `FX_REALISED` account, a rounding leg is never a settlement, a
 * flagged leg survives allocation, and only a reversal or a year-end closing journal may name the
 * realised account.
 */
class SettlementRulePolicyTests {
    private val usd = uuidV7()
    private val kes = uuidV7()

    @Test
    fun `a settlement leg on a foreign monetary account with a realised account passes`() {
        ExchangeRulePolicy.requireSettlementShape(
            listOf(leg(1, PostingSide.DEBIT, kes), leg(2, PostingSide.CREDIT, usd, true)),
            "KES",
            hasRealisedAccount = true,
            accountOf = ::accountOf,
        )
    }

    @Test
    fun `a rule with no flagged leg asks nothing of the chart`() {
        ExchangeRulePolicy.requireSettlementShape(
            listOf(leg(1, PostingSide.DEBIT, kes), leg(2, PostingSide.CREDIT, kes)),
            "KES",
            hasRealisedAccount = false,
            accountOf = { null },
        )
    }

    @Test
    fun `a settlement leg on a functional, non monetary or unknown account is invalid`() {
        listOf(kes, usd, uuidV7()).forEach { account ->
            val refused =
                assertFailsWith<InvalidOperationException> {
                    ExchangeRulePolicy.requireSettlementShape(
                        listOf(leg(1, PostingSide.CREDIT, account, true)),
                        "KES",
                        hasRealisedAccount = true,
                        accountOf = { id -> accountOf(id)?.takeIf { account != usd } },
                    )
                }
            assertEquals(ExchangeRulePolicy.ROUNDING_ACCOUNT_INVALID, refused.code)
        }
    }

    @Test
    fun `two settlement legs of one fact on one account are refused at submission`() {
        val refused =
            assertFailsWith<InvalidOperationException> {
                ExchangeRulePolicy.requireSettlementShape(
                    listOf(
                        leg(1, PostingSide.CREDIT, usd, true),
                        leg(2, PostingSide.CREDIT, usd, true),
                        leg(3, PostingSide.DEBIT, kes),
                    ),
                    "KES",
                    hasRealisedAccount = true,
                    accountOf = ::accountOf,
                )
            }
        assertEquals(ExchangeRulePolicy.ROUNDING_ACCOUNT_INVALID, refused.code)
    }

    @Test
    fun `two facts may each settle one account, for their branches may differ`() {
        ExchangeRulePolicy.requireSettlementShape(
            listOf(
                leg(1, PostingSide.CREDIT, usd, true),
                leg(2, PostingSide.CREDIT, usd, true).copy(amountSource = "OTHER"),
                leg(3, PostingSide.DEBIT, kes),
            ),
            "KES",
            hasRealisedAccount = true,
            accountOf = ::accountOf,
        )
    }

    @Test
    fun `a settlement leg needs the tenant's realised account`() {
        val refused =
            assertFailsWith<InvalidOperationException> {
                ExchangeRulePolicy.requireSettlementShape(
                    listOf(leg(1, PostingSide.CREDIT, usd, true)),
                    "KES",
                    hasRealisedAccount = false,
                    accountOf = ::accountOf,
                )
            }

        assertEquals(PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING, refused.code)
    }

    @Test
    fun `a rounding leg is never a settlement`() {
        assertFailsWith<IllegalArgumentException> {
            PostingRuleLeg(
                legNumber = 1,
                side = null,
                account = LegAccount.Fixed(kes),
                amountSource = null,
                amountPercentage = BigDecimal(100),
                isResidual = false,
                narrative = null,
                isRounding = true,
                settlesAtCarrying = true,
            )
        }
    }

    @Test
    fun `allocation carries the flag of the rule leg onto the posting leg`() {
        val legs =
            PostingRulePolicy.allocate(
                listOf(leg(1, PostingSide.DEBIT, kes), leg(2, PostingSide.CREDIT, usd, true)),
                mapOf(
                    "PRINCIPAL" to
                        FactAmount(
                            MonetaryAmount(BigDecimal("400.00"), "USD"),
                            functionalPerUnitRate = BigDecimal("132"),
                        ),
                ),
                "KES",
            )

        assertEquals(listOf(false, true), legs.map { it.settlesAtCarrying })
    }

    @Test
    fun `only a reversal, a closing or an opening journal may name the realised account`() {
        val realised =
            account(uuidV7(), "KES", AccountClass.INCOME, GlAccountDesignation.FX_REALISED)

        JournalEntryType.entries.forEach { type ->
            val admitted =
                setOf(
                    JournalEntryType.REVERSAL,
                    JournalEntryType.CLOSING,
                    JournalEntryType.OPENING,
                )
            if (type in admitted) {
                GlAccountPostingPolicy.requireAdmitsEntryType(realised, type)
            } else {
                val refused =
                    assertFailsWith<InvalidOperationException> {
                        GlAccountPostingPolicy.requireAdmitsEntryType(realised, type)
                    }
                assertEquals(PostingErrorCodes.FX_REALISED_ACCOUNT_RESTRICTED, refused.code)
            }
        }
        assertTrue(
            runCatching {
                GlAccountPostingPolicy.requireAdmitsEntryType(
                    account(uuidV7(), "KES", AccountClass.INCOME, null),
                    JournalEntryType.STANDARD,
                )
            }.isSuccess,
        )
    }

    private fun leg(
        number: Int,
        side: PostingSide,
        account: UUID,
        settles: Boolean = false,
    ) = PostingRuleLeg(
        legNumber = number,
        side = side,
        account = LegAccount.Fixed(account),
        amountSource = "PRINCIPAL",
        amountPercentage = BigDecimal(100),
        isResidual = false,
        narrative = null,
        settlesAtCarrying = settles,
    )

    private fun accountOf(id: UUID): GlAccount? =
        when (id) {
            usd -> account(id, "USD", AccountClass.ASSET, null, monetary = true)
            kes -> account(id, "KES", AccountClass.ASSET, null)
            else -> null
        }

    private fun account(
        id: UUID,
        currency: String,
        accountClass: AccountClass,
        designation: GlAccountDesignation?,
        monetary: Boolean = false,
    ) = GlAccount(
        id = id,
        organisationId = uuidV7(),
        code = AccountCode.of("1010"),
        name = "Account 1010",
        accountClass = accountClass,
        usage = AccountUsage.POSTABLE,
        status = GlAccountStatus.ACTIVE,
        currencyCode = currency,
        isMonetary = monetary,
        designation = designation,
    )
}
