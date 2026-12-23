package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.PostingLockJournal
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The inter-branch gate's decisions that need no database (#519, ADR 0061 B2, M3, M9): which
 * legs a standard posting across branches must carry in its origin, and which account a
 * reversal across branches needs (none).
 */
class InterBranchGateTests {
    private val organisationId = PostingEngineTestFixture.ORGANISATION_ID
    private val accounts = FakeGlAccountStore(PostingLockJournal())
    private val gate = InterBranchGate(PermissiveGuard(), accounts)
    private val branchB = uuidV7()
    private val amount = MonetaryAmount(BigDecimal("100.00"), "KES")

    @Test
    fun `an opening across branches is admitted from head office, with no origin check`() {
        // ADR 0061 D5 and #520: the approval runs from head office, with no branch origin and no
        // `journal.post_inter_branch`, so the gate admits it as it admits a reversal.
        val headOffice = AccountingContext(organisationId, null, uuidV7(), "corr-open")
        val opening =
            LedgerPostingRequest(
                context = headOffice,
                source = PostingEngineTestFixture.OPENING_SOURCE,
                eventCode = "OPENING_BALANCE",
                entryType = JournalEntryType.OPENING,
                counterpartBranchIds = setOf(branchB),
            )

        gate.admit(opening, headOffice, setOf(branchB))
    }

    @Test
    fun `a reversal across branches needs no inter-branch account, and none is read`() {
        // No INTER_BRANCH account exists. A reversal mirrors journals that already net to zero, so
        // it adds no balancing line and the gate asks for no account (verdict (c)).
        val accountId =
            gate.accountId(
                organisationId,
                JournalEntryType.REVERSAL,
                setOf(null, branchB),
            )

        assertNull(accountId)
    }

    @Test
    fun `a standard posting across branches without an inter-branch account is refused`() {
        val error =
            assertFailsWith<ConflictException> {
                gate.accountId(organisationId, JournalEntryType.STANDARD, setOf(null, branchB))
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING, error.code)
    }

    @Test
    fun `a rounding leg alone does not give a posting across branches its origin leg`() {
        // Every fact is in B; the origin holds only the rounding residue (M9).
        val legs =
            listOf(
                PostingLeg(uuidV7(), PostingSide.DEBIT, amount, branchId = branchB),
                PostingLeg(uuidV7(), PostingSide.CREDIT, amount, branchId = branchB),
                PostingLeg(uuidV7(), PostingSide.CREDIT, amount, isRounding = true),
            )

        val error =
            assertFailsWith<InvalidOperationException> {
                gate.requireOriginLeg(JournalEntryType.STANDARD, legs)
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED, error.code)
    }

    @Test
    fun `an origin leg of the origin's own facts satisfies the rule, beside a rounding leg`() {
        val legs =
            listOf(
                PostingLeg(uuidV7(), PostingSide.CREDIT, amount),
                PostingLeg(uuidV7(), PostingSide.DEBIT, amount, branchId = branchB),
                PostingLeg(uuidV7(), PostingSide.CREDIT, amount, isRounding = true),
            )

        gate.requireOriginLeg(JournalEntryType.STANDARD, legs)
    }

    @Test
    fun `a single-branch posting needs no origin leg check`() {
        val legs = listOf(PostingLeg(uuidV7(), PostingSide.DEBIT, amount, branchId = null))

        gate.requireOriginLeg(JournalEntryType.STANDARD, legs)
    }

    @Test
    fun `the inter-branch account, once designated, is found for a standard posting`() {
        val account = uuidV7()
        accounts.put(
            account,
            GlAccountStatus.ACTIVE,
            designation = GlAccountDesignation.INTER_BRANCH,
        )

        val found = gate.accountId(organisationId, JournalEntryType.STANDARD, setOf(null, branchB))

        assertEquals(account, found)
    }
}
