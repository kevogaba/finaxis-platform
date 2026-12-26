package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The control-account rules of an opening batch against the owner's detail (#520, B5). */
class OpeningDetailCheckTests {
    private val organisation = uuidV7()
    private val batch = uuidV7()
    private val branch = uuidV7()
    private val control = account("2100", ControlSubledgerKind.SAVINGS_DEPOSITS)
    private val cash = account("1000", null)

    @Test
    fun `a control line with no provider for its class is refused as unavailable`() {
        val refusal =
            assertFailsWith<ApplicationException> {
                check(lines = listOf(credit(control, null, "100", 2)), registry = emptyRegistry())
            }
        assertEquals(PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_UNAVAILABLE, refusal.code)
    }

    @Test
    fun `a batch with no control line needs no provider`() {
        check(lines = listOf(debit(cash, null, "100")), registry = emptyRegistry())
    }

    @Test
    fun `a control line agreeing with its total, in head office, passes`() {
        val provider = provider(total(null, "-100", "-100", 2))
        check(
            lines = listOf(credit(control, null, "100", 2)),
            registry = registryOf(provider),
            accounts = listOf(control),
        )
    }

    @Test
    fun `a line agreeing on a branch and currency passes and its key is the branch`() {
        val provider = provider(total(branch, "-50", "-50", 1))
        check(
            lines = listOf(credit(control, branch, "50", 1)),
            registry = registryOf(provider),
            accounts = listOf(control),
        )
    }

    @Test
    fun `a total in a branch the line does not name is a mismatch`() {
        val provider = provider(total(branch, "-50", "-50", 1))
        assertMismatch(
            lines = listOf(credit(control, null, "50", 1)),
            provider = provider,
        )
    }

    @Test
    fun `a total in another currency is not the line's total`() {
        val provider =
            provider(total(null, "-50", "-50", 1).copy(currencyCode = "USD"))
        assertMismatch(lines = listOf(credit(control, null, "50", 1)), provider = provider)
    }

    @Test
    fun `a signed account amount that differs is a mismatch`() {
        val provider = provider(total(null, "-99", "-100", 2))
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider)
    }

    @Test
    fun `a signed functional amount that differs is a mismatch`() {
        val provider = provider(total(null, "-100", "-99", 2))
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider)
    }

    @Test
    fun `a sign flipped by side is a mismatch`() {
        val provider = provider(total(null, "100", "100", 2))
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider)
    }

    @Test
    fun `an item count the line states and the total does not match is a mismatch`() {
        val provider = provider(total(null, "-100", "-100", 3))
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider)
    }

    @Test
    fun `an item count the line omits is not compared`() {
        val provider = provider(total(null, "-100", "-100", 7))
        check(
            lines = listOf(credit(control, null, "100", null)),
            registry = registryOf(provider),
            accounts = listOf(control),
        )
    }

    @Test
    fun `a control line with no total at all is a mismatch`() {
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider())
    }

    @Test
    fun `an extra non-zero total with no line is a mismatch`() {
        val provider =
            provider(
                total(null, "-100", "-100", 2),
                total(branch, "-10", "-10", 1),
            )
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider)
    }

    @Test
    fun `an extra total whose amounts are both zero passes`() {
        val provider =
            provider(
                total(null, "-100", "-100", 2),
                total(branch, "0", "0", 4),
            )
        check(
            lines = listOf(credit(control, null, "100", 2)),
            registry = registryOf(provider),
            accounts = listOf(control),
        )
    }

    @Test
    fun `a repeated total key is a mismatch`() {
        val provider =
            provider(
                total(null, "-100", "-100", 2),
                total(null, "-100", "-100", 2),
            )
        assertMismatch(lines = listOf(credit(control, null, "100", 2)), provider = provider)
    }

    @Test
    fun `a second class's total with no line of its own is a mismatch`() {
        val first = provider(total(null, "-100", "-100", 2))
        val second =
            provider(
                total(null, "-100", "-100", 2),
                kind = ControlSubledgerKind.LOAN_PRINCIPAL,
            )
        assertMismatch(
            lines = listOf(credit(control, null, "100", 2)),
            registry = registryOf(first, second),
        )
    }

    @Test
    fun `a non-zero total with no control line is a mismatch`() {
        val provider = provider(total(null, "-100", "-100", 1))
        assertMismatch(
            lines = listOf(credit(cash, null, "100", null)),
            provider = provider,
        )
    }

    @Test
    fun `a refusal names the account code and never an amount`() {
        val provider = provider(total(null, "-99", "-100", 2))
        val refusal =
            assertFailsWith<ApplicationException> {
                check(
                    lines = listOf(credit(control, null, "100", 2)),
                    registry = registryOf(provider),
                    accounts = listOf(control),
                )
            }
        assertEquals(PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_MISMATCH, refusal.code)
        assertTrue(refusal.message.orEmpty().contains("2100"))
        assertFalse(refusal.message.orEmpty().contains("99"))
    }

    @Test
    fun `the provider is asked for the batch it was given`() {
        val calls = mutableListOf<Pair<UUID, UUID>>()
        val provider =
            object : OpeningSubledgerDetail {
                override val kind = ControlSubledgerKind.SAVINGS_DEPOSITS

                override fun totals(
                    organisationId: UUID,
                    batchId: UUID,
                ): List<OpeningDetailTotal> {
                    calls += organisationId to batchId
                    return listOf(total(null, "-100", "-100", 2))
                }

                override fun posted(posting: OpeningDetailPosting) = Unit

                override fun reversed(posting: OpeningDetailPosting) = Unit
            }
        check(
            lines = listOf(credit(control, null, "100", 2)),
            registry = registryOf(provider),
            accounts = listOf(control),
        )
        assertEquals(listOf(organisation to batch), calls)
    }

    @Test
    fun `a non-control line needs no provider`() {
        check(lines = listOf(debit(cash, null, "1")), registry = emptyRegistry())
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun check(
        lines: List<OpeningLine>,
        registry: OpeningDetailRegistry,
        accounts: List<GlAccount> = listOf(control, cash),
    ) {
        OpeningDetailCheck(registry).require(
            organisationId = organisation,
            batchId = batch,
            lines = lines,
            accountsById = accounts.associateBy { it.id },
        )
    }

    private fun assertMismatch(
        lines: List<OpeningLine>,
        provider: OpeningSubledgerDetail,
    ) = assertMismatch(lines, registryOf(provider))

    private fun assertMismatch(
        lines: List<OpeningLine>,
        registry: OpeningDetailRegistry,
    ) {
        val refusal =
            assertFailsWith<ApplicationException> {
                check(lines, registry, listOf(control, cash))
            }
        assertEquals(PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_MISMATCH, refusal.code)
    }

    private fun emptyRegistry() = OpeningDetailRegistry(emptyList())

    private fun registryOf(vararg providers: OpeningSubledgerDetail) =
        OpeningDetailRegistry(providers.toList())

    private fun provider(
        vararg totals: OpeningDetailTotal,
        kind: ControlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
    ): OpeningSubledgerDetail =
        object : OpeningSubledgerDetail {
            override val kind = kind

            override fun totals(
                organisationId: UUID,
                batchId: UUID,
            ): List<OpeningDetailTotal> = totals.toList()

            override fun posted(posting: OpeningDetailPosting) = Unit

            override fun reversed(posting: OpeningDetailPosting) = Unit
        }

    private fun total(
        branchId: UUID?,
        signed: String,
        signedFunctional: String,
        items: Long,
    ) = OpeningDetailTotal(
        branchId = branchId,
        currencyCode = "KES",
        signedAmount = BigDecimal(signed),
        signedFunctionalAmount = BigDecimal(signedFunctional),
        itemCount = items,
    )

    private fun credit(
        account: GlAccount,
        branchId: UUID?,
        amount: String,
        items: Int?,
    ) = line(account, branchId, PostingSide.CREDIT, amount, items)

    private fun debit(
        account: GlAccount,
        branchId: UUID?,
        amount: String,
    ) = line(account, branchId, PostingSide.DEBIT, amount, null)

    private fun line(
        account: GlAccount,
        branchId: UUID?,
        side: PostingSide,
        amount: String,
        items: Int?,
    ) = OpeningLine(
        lineNumber = 1,
        branchId = branchId,
        accountId = account.id,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = "KES",
        functionalPerUnitRate = BigDecimal.ONE,
        functionalAmount = BigDecimal(amount),
        subledgerItemCount = items,
    )

    private fun account(
        code: String,
        kind: ControlSubledgerKind?,
    ) = GlAccount(
        id = uuidV7(),
        organisationId = organisation,
        code = AccountCode.of(code),
        name = "Account $code",
        accountClass = if (kind == null) AccountClass.ASSET else AccountClass.LIABILITY,
        usage = AccountUsage.POSTABLE,
        status = GlAccountStatus.ACTIVE,
        currencyCode = "KES",
        isControlAccount = kind != null,
        controlSubledgerKind = kind,
    )
}
