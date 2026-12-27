package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.ledger.FakeGlAccountStore
import com.finaxis.platform.accounting.application.ledger.FakeTenantLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.support.PostingLockJournal
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [GlAccountCurrencyPolicy]'s rules, one branch at a time (`V48`, ADR 0050 decisions 1, 6 and 10).
 * `GlAccountCurrencyIntegrationTests` proves them through the chart service and the schema.
 */
class GlAccountCurrencyPolicyTests {
    private val tenants = FakeTenantLookup()
    private var holder: GlAccount? = null
    private val asked = mutableListOf<GlAccountDesignation>()
    private val accounts =
        object : GlAccountStore by FakeGlAccountStore(PostingLockJournal()) {
            override fun findDesignated(
                organisationId: UUID,
                designation: GlAccountDesignation,
            ): GlAccount? = holder.also { asked += designation }
        }
    private val policy = GlAccountCurrencyPolicy(accounts, tenants)

    @Test
    fun `an omitted currency is the functional one and an explicit one is normalised`() {
        assertEquals("KES", policy.currencyFor(ORG, null))
        assertEquals("USD", policy.currencyFor(ORG, "USD"))
    }

    @Test
    fun `a currency nothing settles in is refused`() {
        for (code in listOf("XXX", "XAU", "ABC", "usd")) {
            val failure =
                assertFailsWith<InvalidOperationException>(code) { policy.currencyFor(ORG, code) }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code, code)
        }
    }

    @Test
    fun `a tenant with no functional currency is refused only where one is needed`() {
        tenants.functionalCurrency = null

        val omitted = assertFailsWith<ConflictException> { policy.currencyFor(ORG, null) }
        assertEquals(PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE, omitted.code)
        val income =
            assertFailsWith<ConflictException> {
                policy.requireAdmissible(
                    account().copy(accountClass = AccountClass.INCOME),
                    currentAccountId = null,
                )
            }
        assertEquals(PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE, income.code)

        // An explicit currency on an ordinary account reads no organisation at all.
        assertEquals("USD", policy.currencyFor(ORG, "USD"))
        policy.requireAdmissible(account(currency = "USD"), currentAccountId = null)
        assertEquals(emptyList(), asked, "nothing designated, so no holder is looked up")
    }

    @Test
    fun `only a postable non-control asset or liability account can be watched`() {
        policy.requireAdmissible(account().copy(balanceWatch = BalanceWatchKind.SUSPENSE), null)
        policy.requireAdmissible(
            account().copy(accountClass = AccountClass.LIABILITY, balanceWatch = CLEARING),
            null,
        )
        policy.requireAdmissible(account(currency = "USD").copy(balanceWatch = CLEARING), null)

        listOf(
            account().copy(accountClass = AccountClass.EXPENSE, balanceWatch = CLEARING),
            account().copy(accountClass = AccountClass.EQUITY, balanceWatch = CLEARING),
            account().copy(usage = AccountUsage.HEADER, balanceWatch = CLEARING),
            account(control = true).copy(balanceWatch = CLEARING),
        ).forEach { candidate ->
            val failure =
                assertFailsWith<InvalidOperationException>("$candidate") {
                    policy.requireAdmissible(candidate, currentAccountId = null)
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_BALANCE_WATCH_INVALID, failure.code)
        }
    }

    @Test
    fun `a control account may be in a foreign currency`() {
        policy.requireAdmissible(account(control = true, currency = "USD"), null)
        policy.requireAdmissible(account(control = true), null)
        policy.requireAdmissible(account(currency = "USD"), null)
    }

    @Test
    fun `an income or expense account is functional, a balance-sheet one need not be`() {
        for (accountClass in listOf(AccountClass.INCOME, AccountClass.EXPENSE)) {
            val failure =
                assertFailsWith<InvalidOperationException>("$accountClass") {
                    policy.requireAdmissible(
                        account(currency = "USD").copy(accountClass = accountClass),
                        null,
                    )
                }
            assertEquals(
                PostingErrorCodes.PROFIT_AND_LOSS_ACCOUNT_CURRENCY_NOT_FUNCTIONAL,
                failure.code,
            )
            policy.requireAdmissible(account().copy(accountClass = accountClass), null)
        }
        val balanceSheet = listOf(AccountClass.ASSET, AccountClass.LIABILITY, AccountClass.EQUITY)
        for (accountClass in balanceSheet) {
            val foreign = account(currency = "USD").copy(accountClass = accountClass)
            policy.requireAdmissible(foreign, null)
        }
    }

    @Test
    fun `a tenant with no functional currency cannot hold an income or expense account`() {
        tenants.functionalCurrency = null

        val failure =
            assertFailsWith<ConflictException> {
                policy.requireAdmissible(account().copy(accountClass = AccountClass.INCOME), null)
            }

        assertEquals(PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE, failure.code)
    }

    @Test
    fun `the FX-rounding account has one shape`() {
        val refused =
            listOf(
                rounding().copy(accountClass = AccountClass.ASSET),
                rounding().copy(accountClass = AccountClass.EQUITY),
                rounding().copy(usage = AccountUsage.HEADER),
                rounding().copy(manualPostingAllowed = false),
                rounding().copy(currencyCode = "USD"),
                rounding().copy(
                    isControlAccount = true,
                    controlSubledgerKind = ControlSubledgerKind.LOAN_PRINCIPAL,
                    currencyCode = "KES",
                ),
            )
        refused.forEach { candidate ->
            val failure =
                assertFailsWith<InvalidOperationException>(candidate.toString()) {
                    policy.requireAdmissible(candidate, null)
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID, failure.code)
        }

        policy.requireAdmissible(rounding(), null)
        policy.requireAdmissible(rounding().copy(accountClass = AccountClass.INCOME), null)
    }

    @Test
    fun `the statutory reserve is a functional, non-manual, postable equity account`() {
        val reserve =
            rounding().copy(
                designation = GlAccountDesignation.STATUTORY_RESERVE,
                accountClass = AccountClass.EQUITY,
                manualPostingAllowed = false,
            )
        listOf(
            reserve.copy(accountClass = AccountClass.ASSET),
            reserve.copy(usage = AccountUsage.HEADER),
            reserve.copy(isContraAccount = true),
            reserve.copy(manualPostingAllowed = true),
            reserve.copy(currencyCode = "USD"),
        ).forEach { candidate ->
            val failure =
                assertFailsWith<InvalidOperationException>(candidate.toString()) {
                    policy.requireAdmissible(candidate, null)
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID, failure.code)
        }

        policy.requireAdmissible(reserve, null)
    }

    @Test
    fun `a designation another live account holds is refused, naming it, but not its own`() {
        holder = rounding().copy(id = OTHER, code = AccountCode("5999"))

        val failure =
            assertFailsWith<ConflictException> { policy.requireAdmissible(rounding(), null) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN, failure.code)
        assertEquals(true, "5999" in failure.safeDetail, failure.safeDetail)
        policy.requireAdmissible(rounding(), currentAccountId = OTHER)
        assertEquals(List(2) { GlAccountDesignation.FX_ROUNDING }, asked)
    }

    @Test
    fun `a new account is monetary by class, and only an asset or a liability may be`() {
        assertEquals(true, policy.monetaryDefault(AccountClass.ASSET))
        assertEquals(true, policy.monetaryDefault(AccountClass.LIABILITY))
        for (
        accountClass in
        listOf(AccountClass.EQUITY, AccountClass.INCOME, AccountClass.EXPENSE)
        ) {
            assertEquals(false, policy.monetaryDefault(accountClass))
            val failure =
                assertFailsWith<InvalidOperationException>("$accountClass") {
                    policy.requireAdmissible(
                        account().copy(accountClass = accountClass, isMonetary = true),
                        null,
                    )
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_MONETARY_CLASS_INVALID, failure.code)
        }
        policy.requireAdmissible(account(currency = "USD").copy(isMonetary = true), null)
        policy.requireAdmissible(
            account().copy(accountClass = AccountClass.EQUITY, isMonetary = false),
            null,
        )
    }

    @Test
    fun `the revaluation account is a functional, non-manual income or expense account`() {
        policy.requireAdmissible(revaluation(), currentAccountId = null)
        policy.requireAdmissible(
            revaluation().copy(accountClass = AccountClass.INCOME),
            currentAccountId = null,
        )

        val refused =
            listOf(
                revaluation().copy(accountClass = AccountClass.ASSET),
                revaluation().copy(manualPostingAllowed = true),
                revaluation().copy(usage = AccountUsage.HEADER),
                revaluation().copy(currencyCode = "USD"),
            )
        refused.forEach { candidate ->
            assertFailsWith<InvalidOperationException>("$candidate") {
                policy.requireAdmissible(candidate, currentAccountId = null)
            }
        }
    }

    @Test
    fun `a second revaluation account is refused, and the holder may be re-validated`() {
        holder = revaluation().copy(id = OTHER, code = AccountCode("5991"))

        val failure =
            assertFailsWith<ConflictException> {
                policy.requireAdmissible(revaluation(), currentAccountId = null)
            }
        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN, failure.code)
        assertEquals(listOf(GlAccountDesignation.FX_REVALUATION), asked)

        policy.requireAdmissible(revaluation(), currentAccountId = OTHER)
    }

    private fun revaluation() =
        account().copy(
            code = AccountCode("5990"),
            accountClass = AccountClass.EXPENSE,
            manualPostingAllowed = false,
            designation = GlAccountDesignation.FX_REVALUATION,
        )

    @Test
    fun `the inter-branch account is a plain, unwatched, non-monetary asset or liability`() {
        val interBranch = account().copy(designation = GlAccountDesignation.INTER_BRANCH)
        policy.requireAdmissible(interBranch, null)
        policy.requireAdmissible(interBranch.copy(accountClass = AccountClass.LIABILITY), null)
        // Monetary by class for every other account, and never for this one (V70, ADR 0061 A1).
        assertEquals(true, policy.monetaryDefault(AccountClass.ASSET))
        assertEquals(
            false,
            policy.monetaryDefault(AccountClass.ASSET, GlAccountDesignation.INTER_BRANCH),
        )
        assertEquals(
            true,
            policy.monetaryDefault(AccountClass.ASSET, GlAccountDesignation.FX_ROUNDING),
        )

        listOf(
            interBranch.copy(accountClass = AccountClass.EQUITY),
            interBranch.copy(accountClass = AccountClass.INCOME),
            interBranch.copy(usage = AccountUsage.HEADER),
            interBranch.copy(isContraAccount = true),
            account(control = true).copy(
                designation = GlAccountDesignation.INTER_BRANCH,
            ),
            interBranch.copy(manualPostingAllowed = true),
            interBranch.copy(isMonetary = true),
            interBranch.copy(balanceWatch = CLEARING),
            interBranch.copy(currencyCode = "USD"),
        ).forEach { candidate ->
            val failure =
                assertFailsWith<InvalidOperationException>("$candidate") {
                    policy.requireAdmissible(candidate, null)
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID, failure.code)
        }
    }

    @Test
    fun `a second inter-branch account is refused, and the holder may be re-validated`() {
        val interBranch = account().copy(designation = GlAccountDesignation.INTER_BRANCH)
        holder = interBranch.copy(id = OTHER, code = AccountCode("1900"))

        val failure =
            assertFailsWith<ConflictException> { policy.requireAdmissible(interBranch, null) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN, failure.code)
        policy.requireAdmissible(interBranch, currentAccountId = OTHER)
        assertEquals(List(2) { GlAccountDesignation.INTER_BRANCH }, asked)
    }

    @Test
    fun `a payments clearing account is a watched, non-manual asset or liability`() {
        listOf(
            GlAccountDesignation.RECEIPTS_CLEARING,
            GlAccountDesignation.PAYOUTS_CLEARING,
        ).forEach { designation ->
            val clearing = account().copy(designation = designation, balanceWatch = CLEARING)
            policy.requireAdmissible(clearing, null)
            policy.requireAdmissible(clearing.copy(accountClass = AccountClass.LIABILITY), null)

            requireShapeRefused(
                clearing.copy(accountClass = AccountClass.EXPENSE, balanceWatch = null),
                clearing.copy(usage = AccountUsage.HEADER, balanceWatch = null),
                clearing.copy(isContraAccount = true),
                account(control = true).copy(designation = designation),
                clearing.copy(manualPostingAllowed = true),
                clearing.copy(balanceWatch = null),
                clearing.copy(balanceWatch = BalanceWatchKind.SUSPENSE),
                clearing.copy(currencyCode = "USD"),
            )
        }
    }

    @Test
    fun `the cash over and short account is a non-manual income or expense`() {
        val difference =
            rounding().copy(
                designation = GlAccountDesignation.CASH_OVER_SHORT,
                manualPostingAllowed = false,
            )
        policy.requireAdmissible(difference, null)
        policy.requireAdmissible(difference.copy(accountClass = AccountClass.INCOME), null)

        requireShapeRefused(
            difference.copy(accountClass = AccountClass.ASSET),
            difference.copy(usage = AccountUsage.HEADER),
            difference.copy(isContraAccount = true),
            difference.copy(manualPostingAllowed = true),
            difference.copy(currencyCode = "USD"),
        )
    }

    private fun requireShapeRefused(vararg candidates: GlAccount) {
        candidates.forEach { candidate ->
            val failure =
                assertFailsWith<InvalidOperationException>("$candidate") {
                    policy.requireAdmissible(candidate, null)
                }
            assertEquals(PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID, failure.code)
        }
    }

    private fun account(
        control: Boolean = false,
        currency: String = "KES",
    ) = GlAccount(
        id = ACCOUNT,
        organisationId = ORG,
        code = AccountCode("1010"),
        name = "Account",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        status = GlAccountStatus.DRAFT,
        currencyCode = currency,
        isControlAccount = control,
        controlSubledgerKind = if (control) ControlSubledgerKind.LOAN_PRINCIPAL else null,
    )

    private fun rounding() =
        account().copy(
            code = AccountCode("5900"),
            accountClass = AccountClass.EXPENSE,
            manualPostingAllowed = true,
            designation = GlAccountDesignation.FX_ROUNDING,
        )

    private companion object {
        val CLEARING = BalanceWatchKind.CLEARING
        val ORG: UUID = UUID.fromString("0192f000-0000-7000-8000-000000000001")
        val ACCOUNT: UUID = UUID.fromString("0192f000-0000-7000-8000-000000000002")
        val OTHER: UUID = UUID.fromString("0192f000-0000-7000-8000-000000000003")
    }
}
