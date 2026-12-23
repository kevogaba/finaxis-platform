package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The OPENING entry type in the engine (#520, ADR 0061 D5 and B4). Only the accounting module
 * posts one. A branch's postability is checked for it, where a year-end close's is waived. A
 * backdated opening needs no prior-period break-glass. The reversal waiver is for a `REVERSAL`
 * of an opening alone.
 */
class PostingEngineOpeningTests : PostingEngineTestFixture() {
    @Test
    fun `an opening journal from a product module is refused and nothing is written`() {
        val failure =
            assertFailsWith<ApplicationException> {
                engine.post(openingRequest(source = SOURCE_1), explicit(legs()))
            }

        assertEquals(PostingErrorCodes.CONTEXT_MISMATCH, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `an opening journal is refused at a suspended branch, where a closing journal is not`() {
        tenants.branchPostable = false

        val opening =
            assertFailsWith<ConflictException> {
                engine.post(openingRequest(), explicit(legs()))
            }
        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, opening.code)
        assertNothingWritten()

        // The year-end close waives the branch's postability (ADR 0049), so it still posts.
        val closing =
            LedgerPostingRequest(
                context = context,
                source = OPENING_SOURCE,
                eventCode = "YEAR_END_CLOSE",
                entryType = JournalEntryType.CLOSING,
            )
        engine.post(closing, explicit(legs()))
        assertEquals(1, journals.entries.size)
    }

    @Test
    fun `a backdated opening needs no prior-period break-glass, where a standard journal does`() {
        val backdated = PostingDateRequest(postingDate = TODAY.minusDays(2))
        breakGlass.refusedBreakGlassCode = "journal.post_prior_period"

        val standard =
            LedgerPostingRequest(
                context = context,
                source = SOURCE_1,
                eventCode = "SAVINGS_DEPOSIT",
                entryType = JournalEntryType.STANDARD,
                dates = backdated,
            )
        assertFailsWith<MissingPermissionException> { engine.post(standard, explicit(legs())) }
        assertEquals(0, journals.entries.size)

        engine.post(openingRequest(dates = backdated), explicit(legs()))

        assertEquals(1, journals.entries.size)
    }

    @Test
    fun `the reversal waiver is refused unless the journal reverses an opening's reversal`() {
        assertFailsWith<IllegalArgumentException> {
            LedgerPostingRequest(
                context = context,
                source = SOURCE_1,
                eventCode = "SAVINGS_DEPOSIT",
                entryType = JournalEntryType.STANDARD,
                reversesOpening = true,
            )
        }

        val reversal =
            LedgerPostingRequest(
                context = context,
                source = SOURCE_1,
                eventCode = "SAVINGS_DEPOSIT",
                entryType = JournalEntryType.REVERSAL,
                reversesOpening = true,
            )
        assertTrue(reversal.reversesOpening)
    }
}
