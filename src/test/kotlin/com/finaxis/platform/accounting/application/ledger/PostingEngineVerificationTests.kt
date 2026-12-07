package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.CurrencyLockMode
import com.finaxis.platform.accounting.support.PostingLockJournal
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The engine's verification read, driven with fakes (INV-4): a line that disagrees with its header
 * on any dimension, or a header that does not match its stored lines, rolls the posting back and
 * names what diverged.
 *
 * Split out of [PostingEngineTests] (#405), over the shared [PostingEngineTestFixture].
 */
class PostingEngineVerificationTests : PostingEngineTestFixture() {
    @Test
    fun `a line stored in a different fiscal period from its header rolls the posting back`() {
        // A line can balance to the last cent and still be wrong. `journal_line` denormalises the
        // period, and the reporting reads group on that column directly, so a line filed against
        // another period is money that reconciles here and lands in the wrong month downstream.
        // Against an in-memory store, so this is the verification read alone. In the database
        // `fk_journal_line_entry_agreement` (V40) refuses such a line first; the engine's read is
        // the second line of defence for when that key is bypassed.
        journals.storeLineAs = { it.copy(fiscalPeriodId = uuidV7()) }

        val failure =
            assertFailsWith<IllegalStateException> { engine.post(request(), explicit(legs())) }

        assertTrue(
            failure.message.orEmpty().contains("disagree with their header on fiscal period"),
            failure.message,
        )
        assertTrue(
            journals.requests.none { it.status == PostingRequestStatus.POSTED },
            "the request must not be marked posted when verification fails",
        )
    }

    @Test
    fun `a line stored against a different branch from its header rolls the posting back`() {
        // Branch is the nullable dimension, so it is the one a value-by-value comparison in Kotlin
        // gets wrong: the check has to be NULL-safe in both directions.
        journals.storeLineAs = { it.copy(branchId = null) }

        val failure =
            assertFailsWith<IllegalStateException> { engine.post(request(), explicit(legs())) }

        assertTrue(
            failure.message.orEmpty().contains("disagree with their header on branch"),
            failure.message,
        )
    }

    @Test
    fun `every dimension a line diverges on is named in the failure`() {
        journals.storeLineAs = {
            it.copy(
                fiscalPeriodId = uuidV7(),
                postingDate = it.postingDate.plusDays(1),
                functionalCurrencyCode = "USD",
            )
        }

        val failure =
            assertFailsWith<IllegalStateException> { engine.post(request(), explicit(legs())) }

        val message = failure.message.orEmpty()
        assertTrue(message.contains("fiscal period"), message)
        assertTrue(message.contains("posting date"), message)
        assertTrue(message.contains("functional currency"), message)
    }

    @Test
    fun `a header that does not match its stored lines rolls the posting back`() {
        // The INV-4 enforcement point: what the database holds, not what the engine believes it
        // wrote. The store drops a line to simulate a defect between the two.
        journals.dropLastLine = true

        val failure =
            assertFailsWith<IllegalStateException> { engine.post(request(), explicit(legs())) }

        assertTrue(failure.message.orEmpty().contains("does not match its lines"), failure.message)
        assertTrue(
            journals.requests.none { it.status == PostingRequestStatus.POSTED },
            "the request must not be marked posted when verification fails",
        )
    }
}
