package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The eligibility pass the posting engine and the administrator's dry run now share (issue #95).
 *
 * Two things are under test and only one of them is "does it refuse the bad thing". The other is
 * the **order** it refuses in: a leg can be defective in more than one way at once, and because
 * there is exactly one validator, the code a caller sees must not depend on which caller ran it.
 * `a leg defective twice reports the first check that fails, not the worst problem` is the
 * assertion that pins that, and it is the one that fails if someone reorders the checks for
 * readability.
 */
class PostingLegsPolicyTests {
    private val cash = uuidV7()
    private val liability = uuidV7()

    @Test
    fun `a balanced pair of legs settles to storage scale and reports its totals`() {
        val settled =
            PostingLegsPolicy.settle(
                listOf(debit("100.00"), credit("100.00")),
                FUNCTIONAL,
                accounts(),
            )

        assertEquals(2, settled.legs.size, "both legs survive the pass")
        assertEquals(
            listOf("100.000000", "100.000000"),
            settled.legs.map { it.amount.amount.toPlainString() },
            "settlement rescales to MoneyPolicy.STORAGE_SCALE, which is what a journal stores",
        )
        assertEquals(
            MoneyPolicy.STORAGE_SCALE,
            settled.totalDebit.scale(),
            "the totals are at storage scale too, because they are summed from settled legs",
        )
        assertEquals(0, settled.totalDebit.compareTo(BigDecimal("100")), "debits total 100")
        assertEquals(0, settled.totalCredit.compareTo(BigDecimal("100")), "credits total 100")
    }

    @Test
    fun `a single leg cannot balance and is refused before any account is read`() {
        var reads = 0
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(listOf(debit("100.00")), FUNCTIONAL) { id ->
                    reads++
                    accounts()(id)
                }
            }

        assertEquals(
            PostingErrorCodes.UNBALANCED_POSTING,
            failure.code,
            "fewer than two legs is an unbalanced posting, not a missing account",
        )
        assertEquals(
            "A journal needs at least two legs.",
            failure.safeDetail,
            "the engine's own message, unchanged",
        )
        assertEquals(0, reads, "the leg count is checked before any account lookup")
    }

    @Test
    fun `no legs at all is refused the same way`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(emptyList(), FUNCTIONAL, accounts())
            }

        assertEquals(
            PostingErrorCodes.UNBALANCED_POSTING,
            failure.code,
            "an empty posting is refused rather than treated as trivially balanced",
        )
    }

    @Test
    fun `a leg in a currency other than the functional one is refused`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00", currency = "USD"), credit("100.00")),
                    FUNCTIONAL,
                    accounts(),
                )
            }

        assertEquals(
            PostingErrorCodes.CURRENCY_NOT_SUPPORTED,
            failure.code,
            "ADR 0019 ships no rate table, so a foreign leg is refused rather than converted",
        )
        assertEquals(
            "Postings are accepted in the functional currency KES only; no exchange rate is " +
                "configured.",
            failure.safeDetail,
            "the engine's own message, unchanged, naming the currency that is accepted",
        )
    }

    @Test
    fun `a leg naming an account that cannot be read is refused as not postable`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), credit("100.00")),
                    FUNCTIONAL,
                ) { if (it == cash) postable(cash) else null }
            }

        assertEquals(
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            failure.code,
            "an account the caller could not resolve is refused under the published code",
        )
        assertEquals(
            "A referenced general-ledger account does not exist.",
            failure.safeDetail,
            "the engine's own message for an account it could not lock",
        )
    }

    @Test
    fun `a leg naming a deactivated account is refused`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), credit("100.00")),
                    FUNCTIONAL,
                ) {
                    if (it == cash) {
                        postable(cash)
                    } else {
                        postable(liability).copy(status = GlAccountStatus.INACTIVE)
                    }
                }
            }

        assertEquals(
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            failure.code,
            "GlAccountPostingPolicy decides postability; this pass only routes the account to it",
        )
    }

    @Test
    fun `debits that do not equal credits are refused`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), credit("99.00")),
                    FUNCTIONAL,
                    accounts(),
                )
            }

        assertEquals(PostingErrorCodes.UNBALANCED_POSTING, failure.code, "INV-1 is not negotiable")
        assertEquals(
            "Debit and credit totals must be equal and positive.",
            failure.safeDetail,
            "the engine's own message, unchanged",
        )
    }

    @Test
    fun `two legs on the same side balance to zero on the other and are refused`() {
        // Both totals equal only vacuously here: the credit side is zero, so the posting is not
        // balanced in any accounting sense, and the signum guard is what says so.
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), debit("100.00")),
                    FUNCTIONAL,
                    accounts(),
                )
            }

        assertEquals(
            PostingErrorCodes.UNBALANCED_POSTING,
            failure.code,
            "a posting with nothing on one side is refused, not accepted as 100 against 0",
        )
    }

    @Test
    fun `a leg defective twice reports the first check that fails, not the worst problem`() {
        // One leg, wrong currency AND an account that is not postable. The order is contract:
        // amount, then currency, then account. Whichever caller runs this pass must see the same
        // code, or the dry run and the posting have diverged again - which is the whole defect.
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00", currency = "USD"), credit("100.00")),
                    FUNCTIONAL,
                ) { postable(it).copy(usage = AccountUsage.HEADER) }
            }

        assertEquals(
            PostingErrorCodes.CURRENCY_NOT_SUPPORTED,
            failure.code,
            "currency is checked before the account, per leg, in leg order",
        )
    }

    @Test
    fun `the account of the first defective leg wins, not the lowest account id`() {
        // The engine locks accounts in ascending id order; this pass walks legs in leg order. The
        // two are different orders on purpose, and a caller reading a defect must be told about
        // the leg it wrote, not about whichever account happens to sort first.
        val first = UUID(0, 2)
        val second = UUID(0, 1)
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(
                        debit("100.00").copy(accountId = first),
                        credit("100.00").copy(accountId = second),
                    ),
                    FUNCTIONAL,
                ) { if (it == first) null else postable(second) }
            }

        assertEquals(
            "A referenced general-ledger account does not exist.",
            failure.safeDetail,
            "the first leg is judged first even though its account sorts last",
        )
    }

    @Test
    fun `a zero amount is refused by the money policy before the currency is looked at`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("0.00", currency = "USD"), credit("100.00")),
                    FUNCTIONAL,
                    accounts(),
                )
            }

        assertEquals(
            MoneyPolicy.AMOUNT_NOT_POSITIVE,
            failure.code,
            "the amount is settled first, so a non-positive amount pre-empts the currency check",
        )
    }

    /**
     * RUL-14 (#365, `INV-14`): a line that moves a control account has to name the sub-ledger
     * position it moved, or the reconciliation drill-down cannot localise a break.
     */
    @Test
    fun `a line on a control account without a sub-ledger reference is refused`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), credit("100.00")),
                    FUNCTIONAL,
                ) { if (it == liability) control(it) else postable(it) }
            }

        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED, failure.code)
    }

    @Test
    fun `a control account line that names its position settles, and a plain account needs none`() {
        val settled =
            PostingLegsPolicy.settle(
                listOf(debit("100.00"), credit("100.00").copy(subledgerReference = "SAV-1")),
                FUNCTIONAL,
            ) { if (it == liability) control(it) else postable(it) }

        assertEquals(listOf(null, "SAV-1"), settled.legs.map { it.subledgerReference })
    }

    @Test
    fun `the control account check comes after the account's own eligibility`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), credit("100.00")),
                    FUNCTIONAL,
                ) { control(it).copy(status = GlAccountStatus.INACTIVE) }
            }

        assertEquals(
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            failure.code,
            "an account that cannot be posted to is refused as that, whatever its class",
        )
    }

    @Test
    fun `a reversal takes back the lines the original wrote and needs no new reference`() {
        val settled =
            PostingLegsPolicy.settleReversal(
                listOf(debit("100.00"), credit("100.00")),
                FUNCTIONAL,
            ) { control(it) }

        assertEquals(2, settled.legs.size)
    }

    /**
     * PST-18 (#398): a leg narrative `chk_journal_line_narrative` cannot store is refused by name
     * here, by the dry run and the engine alike, not as a constraint violation on the line insert.
     * Measured in code points, as PostgreSQL's `char_length` measures it.
     */
    @Test
    fun `a leg narrative longer than its column is refused by name, the bound itself settles`() {
        val emoji = "\uD83D\uDE00"
        val failure =
            assertFailsWith<InvalidRequestException> {
                PostingLegsPolicy.settle(
                    listOf(debit("100.00"), credit("100.00").copy(narrative = "n".repeat(501))),
                    FUNCTIONAL,
                    accounts(),
                )
            }
        assertEquals(PostingErrorCodes.POSTING_REQUEST_FIELD_INVALID, failure.code)
        assertTrue(failure.message.orEmpty().contains("leg narrative"), "${failure.message}")

        val settled =
            PostingLegsPolicy.settle(
                listOf(debit("100.00"), credit("100.00").copy(narrative = emoji.repeat(500))),
                FUNCTIONAL,
                accounts(),
            )
        assertEquals(2, settled.legs.size)
    }

    /**
     * PST-22 (#398): every leg is storable on its own (17 integer digits), but the header's total
     * column is `NUMERIC(23, 6)` too, so a balanced journal whose side sums past it is refused by
     * name; one at the bound still settles.
     */
    @Test
    fun `a balanced total the header cannot store is refused, one at the bound settles`() {
        val largest = "99999999999999999"
        val half = "50000000000000000"
        val failure =
            assertFailsWith<InvalidOperationException> {
                PostingLegsPolicy.settle(
                    listOf(debit(half), debit(half), credit(half), credit(half)),
                    FUNCTIONAL,
                    accounts(),
                )
            }
        assertEquals(PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE, failure.code)

        val settled =
            PostingLegsPolicy.settle(
                listOf(debit("49999999999999999"), debit(half), credit(largest)),
                FUNCTIONAL,
                accounts(),
            )
        assertEquals(0, BigDecimal(largest).compareTo(settled.totalDebit))
    }

    private fun control(id: UUID) =
        postable(id).copy(
            isControlAccount = true,
            controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
        )

    private fun debit(
        amount: String,
        currency: String = FUNCTIONAL,
    ) = PostingLeg(cash, PostingSide.DEBIT, MonetaryAmount(BigDecimal(amount), currency))

    private fun credit(
        amount: String,
        currency: String = FUNCTIONAL,
    ) = PostingLeg(liability, PostingSide.CREDIT, MonetaryAmount(BigDecimal(amount), currency))

    /** Every account resolves, and every one is postable: the lookup that gets out of the way. */
    private fun accounts(): (UUID) -> GlAccount = { postable(it) }

    private fun postable(id: UUID) =
        GlAccount(
            id = id,
            organisationId = ORGANISATION,
            code = AccountCode.of("1010"),
            name = "Account 1010",
            accountClass = AccountClass.ASSET,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
        )

    private companion object {
        const val FUNCTIONAL = "KES"
        val ORGANISATION: UUID = uuidV7()
    }
}
