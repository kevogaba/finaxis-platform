package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The APPROPRIATION entry type in the engine (#524, ADR 0061 D11): only accounting posts it, and
 * it posts on no authority of its own, so a branch's postability and the prior-period break-glass
 * apply to it as to an ordinary journal.
 */
class PostingEngineAppropriationTests : PostingEngineTestFixture() {
    @Test
    fun `an appropriation from a product module is refused and nothing is written`() {
        val failure =
            assertFailsWith<ApplicationException> {
                engine.post(request(source = SOURCE_1), explicit(legs()))
            }

        assertEquals(PostingErrorCodes.CONTEXT_MISMATCH, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `an appropriation is refused at a suspended branch`() {
        tenants.branchPostable = false

        val failure =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }

        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a backdated appropriation needs the prior-period break-glass`() {
        breakGlass.refusedBreakGlassCode = "journal.post_prior_period"

        assertFailsWith<MissingPermissionException> {
            engine.post(
                request(dates = PostingDateRequest(postingDate = TODAY.minusDays(2))),
                explicit(legs()),
            )
        }
        assertEquals(0, journals.entries.size)
    }

    @Test
    fun `an appropriation posts its functional legs as one journal of its type`() {
        engine.post(request(), explicit(legs()))

        assertEquals(1, journals.entries.size)
        assertEquals(JournalEntryType.APPROPRIATION, journals.entries.single().entryType)
    }

    private fun request(
        dates: PostingDateRequest = PostingDateRequest(),
        source: AccountingSourceReference = APPROPRIATION_SOURCE,
    ) = LedgerPostingRequest(
        context = context,
        source = source,
        eventCode = "SURPLUS_APPROPRIATION",
        entryType = JournalEntryType.APPROPRIATION,
        dates = dates,
    )

    private companion object {
        val APPROPRIATION_SOURCE =
            AccountingSourceReference("accounting", "SURPLUS_APPROPRIATION", uuidV7(), "app-1")
    }
}
