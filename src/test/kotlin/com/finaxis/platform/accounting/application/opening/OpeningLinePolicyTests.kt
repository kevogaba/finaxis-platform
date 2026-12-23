package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The line rules of an opening batch (#520, D4, R5, R6): one first failure per line. */
class OpeningLinePolicyTests {
    private val organisation = uuidV7()
    private val branch = uuidV7()
    private val cash = account("1000")
    private val usd = account("1100", currency = "USD")
    private val known = setOf(branch)
    private val accounts = listOf(cash, usd).associateBy { it.id }

    @Test
    fun `a valid functional line passes`() {
        assertProblems(listOf(line(1, cash.id, amount = "100")))
    }

    @Test
    fun `an account no tenant holds is account unknown`() {
        assertProblems(listOf(line(1, uuidV7())), OpeningLineCodes.ACCOUNT_UNKNOWN)
    }

    @Test
    fun `an inactive account is not postable`() {
        val draft = account("1200", status = GlAccountStatus.DRAFT)
        assertProblems(
            listOf(line(1, draft.id)),
            OpeningLineCodes.ACCOUNT_NOT_POSTABLE,
            accounts = mapOf(draft.id to draft),
        )
    }

    @Test
    fun `a header account is not postable`() {
        val header = account("1300", usage = AccountUsage.HEADER)
        assertProblems(
            listOf(line(1, header.id)),
            OpeningLineCodes.ACCOUNT_NOT_POSTABLE,
            accounts = mapOf(header.id to header),
        )
    }

    @Test
    fun `an inter-branch account does not admit an opening line`() {
        val interBranch = account("1400", designation = GlAccountDesignation.INTER_BRANCH)
        assertProblems(
            listOf(line(1, interBranch.id)),
            OpeningLineCodes.ACCOUNT_RESTRICTED,
            accounts = mapOf(interBranch.id to interBranch),
        )
    }

    @Test
    fun `a fx revaluation account admits an opening line`() {
        val revaluation =
            account(
                "7100",
                accountClass = AccountClass.INCOME,
                designation = GlAccountDesignation.FX_REVALUATION,
            )
        assertProblems(
            listOf(line(1, revaluation.id)),
            accounts =
                mapOf(revaluation.id to revaluation),
        )
    }

    @Test
    fun `a branch the tenant does not hold is branch unknown, and so is an unresolved code`() {
        assertProblems(
            listOf(line(1, cash.id, branchId = uuidV7())),
            OpeningLineCodes.BRANCH_UNKNOWN,
        )
        assertProblems(
            listOf(line(1, cash.id, branchUnresolved = true)),
            OpeningLineCodes.BRANCH_UNKNOWN,
        )
    }

    @Test
    fun `a line in another currency than its account is a currency mismatch`() {
        assertProblems(
            listOf(line(1, usd.id, currency = "KES", rate = null)),
            OpeningLineCodes.CURRENCY_MISMATCH,
        )
    }

    @Test
    fun `an amount that is not positive or carries too many digits is amount invalid`() {
        assertProblems(listOf(line(1, cash.id, amount = "0")), OpeningLineCodes.AMOUNT_INVALID)
        assertProblems(listOf(line(1, cash.id, amount = "-5")), OpeningLineCodes.AMOUNT_INVALID)
        assertProblems(listOf(line(1, cash.id, amount = "10.005")), OpeningLineCodes.AMOUNT_INVALID)
    }

    @Test
    fun `a foreign line needs a positive rate and a functional line needs none or one`() {
        assertProblems(
            listOf(line(1, usd.id, currency = "USD", rate = null)),
            OpeningLineCodes.RATE_INVALID,
        )
        assertProblems(
            listOf(line(1, usd.id, currency = "USD", rate = BigDecimal.ZERO)),
            OpeningLineCodes.RATE_INVALID,
        )
        assertProblems(
            listOf(line(1, cash.id, rate = BigDecimal("2"))),
            OpeningLineCodes.RATE_INVALID,
        )
        assertProblems(listOf(line(1, usd.id, currency = "USD", rate = BigDecimal("130.25"))))
    }

    @Test
    fun `a line whose functional amount rounds to zero is refused`() {
        assertProblems(
            listOf(line(1, usd.id, currency = "USD", amount = "1", rate = BigDecimal("0.0000001"))),
            OpeningLineCodes.ROUNDS_TO_ZERO,
        )
    }

    @Test
    fun `an account in the same branch twice is a duplicate, and a branch apart is not`() {
        assertProblems(
            listOf(line(1, cash.id), line(2, cash.id)),
            OpeningLineCodes.DUPLICATE_ACCOUNT,
        )
        assertProblems(
            listOf(line(1, cash.id), line(2, cash.id, branchId = branch)),
            knownBranches = known,
        )
    }

    @Test
    fun `a line that breaks two rules is reported once, under the first`() {
        val problems =
            OpeningLinePolicy.validate(
                listOf(line(7, cash.id, amount = "0", branchId = uuidV7())),
                accounts,
                known,
                "KES",
            )
        assertEquals(listOf(OpeningLineProblem(7, OpeningLineCodes.BRANCH_UNKNOWN)), problems)
    }

    @Test
    fun `derive rounds the functional amount once, half even, at the functional minor unit`() {
        val derived =
            OpeningLinePolicy.derive(
                line(1, usd.id, currency = "USD", amount = "0.125", rate = BigDecimal("1")),
                usd,
                1,
                "KES",
            )
        assertEquals(BigDecimal("0.12"), derived.functionalAmount)
        assertEquals(usd.id, derived.accountId)
        assertEquals("USD", derived.currencyCode)
    }

    @Test
    fun `derive carries a functional line at rate one`() {
        val derived = OpeningLinePolicy.derive(line(1, cash.id, amount = "250.00"), cash, 1, "KES")
        assertEquals(BigDecimal.ONE, derived.functionalPerUnitRate)
        assertEquals(BigDecimal("250.00"), derived.functionalAmount)
    }

    @Test
    fun `an empty batch and one above the bound are refused with their own codes`() {
        assertEquals(
            PostingErrorCodes.OPENING_BATCH_EMPTY,
            assertFailsWith<InvalidOperationException> { OpeningLinePolicy.requireSize(0) }.code,
        )
        assertEquals(
            PostingErrorCodes.OPENING_BATCH_TOO_LARGE,
            assertFailsWith<InvalidOperationException> { OpeningLinePolicy.requireSize(2001) }.code,
        )
        OpeningLinePolicy.requireSize(2000)
    }

    private fun assertProblems(
        lines: List<OpeningLineInput>,
        vararg codes: String,
        accounts: Map<UUID, GlAccount> = this.accounts,
        knownBranches: Set<UUID> = known,
    ) {
        val problems = OpeningLinePolicy.validate(lines, accounts, knownBranches, "KES")
        assertEquals(codes.toList(), problems.map { it.code }, "problems $problems")
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun line(
        number: Int,
        accountId: UUID?,
        amount: String = "100",
        currency: String = "KES",
        rate: BigDecimal? = null,
        branchId: UUID? = null,
        branchUnresolved: Boolean = false,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = accountId,
        branchId = branchId,
        branchUnresolved = branchUnresolved,
        side = PostingSide.DEBIT,
        amount = BigDecimal(amount),
        currencyCode = currency,
        exchangeRate = rate,
        subledgerItemCount = null,
    )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun account(
        code: String,
        currency: String = "KES",
        status: GlAccountStatus = GlAccountStatus.ACTIVE,
        usage: AccountUsage = AccountUsage.POSTABLE,
        accountClass: AccountClass = AccountClass.ASSET,
        designation: GlAccountDesignation? = null,
    ) = GlAccount(
        id = uuidV7(),
        organisationId = organisation,
        code = AccountCode.of(code),
        name = "Account $code",
        accountClass = accountClass,
        usage = usage,
        status = status,
        currencyCode = currency,
        designation = designation,
    )
}
