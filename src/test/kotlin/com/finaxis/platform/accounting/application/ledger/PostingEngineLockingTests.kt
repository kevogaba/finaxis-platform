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
 * The engine's lock chain, driven with fakes (ADR 0023, PST-19): the functional-currency lock is
 * taken shared and first, a currency that changed under it is refused, a replay takes no lock, and
 * accounts are locked in PostgreSQL's ascending uuid order.
 *
 * Split out of [PostingEngineTests] (#405), over the shared [PostingEngineTestFixture].
 */
class PostingEngineLockingTests : PostingEngineTestFixture() {
    @Test
    fun `a new posting takes the currency lock shared, before the period and account locks`() {
        // Ordering is the deadlock argument: the currency lock is a strict prefix of the posting's
        // lock chain, so no future flow can acquire it and a period or account lock in the opposite
        // order. Shared, so two postings in one tenant never wait on each other.
        //
        // Asserted as one observed sequence out of the shared journal, because a prefix is a claim
        // about order and nothing else. Counting acquisitions per fake instead - "the currency lock
        // was taken" and "the period lock was taken" - is satisfied just as happily by the reverse
        // order, which is precisely the arrangement the ADR argues is unsafe.
        engine.post(request(), explicit(legs()))

        assertEquals(listOf(CurrencyLockMode.SHARED), currencyLock.acquisitions, "shared, not one")
        assertEquals(
            listOf(
                PostingLockJournal.CURRENCY_SHARED,
                PostingLockJournal.PERIOD,
                PostingLockJournal.ACCOUNT,
                PostingLockJournal.ACCOUNT,
            ),
            lockJournal.acquisitions,
            "currency first, then the period, then one lock per account the legs name",
        )
    }

    @Test
    fun `a posting whose currency changed under the lock is refused, not written`() {
        // The reverse of the race the lock closes, and the one the lock alone does not close. The
        // currency is read BEFORE the claim, because the idempotency fingerprint is computed from
        // it - and that read cannot be under the lock, because a replay is answered from the claim
        // and must take no tenant-wide lock. So a base_currency change can still commit in between,
        // and without the re-read this tenant's very first journal would be denominated in the
        // currency it declared a moment ago while it now declares another: the same divergence,
        // approached from the other side.
        //
        // Against the real adapter the re-read is a LOCKING read, and at SERIALIZABLE it aborts
        // the transaction rather than ever returning a different value - which is what actually
        // closes the window, and is proved in FunctionalCurrencyFreezeIntegrationTests. What is
        // asserted here is the engine's own statement of the invariant: handed two currencies, it
        // refuses and writes nothing rather than picking one.
        tenants.functionalCurrencyUnderLock = "USD"

        val failure =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }

        assertEquals(PostingErrorCodes.FUNCTIONAL_CURRENCY_CHANGED, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a replay takes no currency lock at all`() {
        // A retry of an already committed posting cannot be a tenant's first, so it has nothing to
        // serialise against - and making every retry wait on a tenant-wide lock would undo the
        // "claim first, skip everything" property ADR 0023 exists to protect.
        engine.post(request(), explicit(legs()))
        journals.commitClaims()
        currencyLock.acquisitions.clear()
        lockJournal.clear()

        engine.post(request(), explicit(legs()))

        assertTrue(currencyLock.acquisitions.isEmpty(), "a replay serialises against nothing")
        assertTrue(lockJournal.acquisitions.isEmpty(), "and takes no period or account lock either")
    }

    @Test
    fun `accounts are locked in ascending id order before their eligibility is validated`() {
        engine.post(request(), explicit(legs()))

        val expected = listOf(DEBIT_ACCOUNT, CREDIT_ACCOUNT).sorted()
        assertEquals(expected, accounts.postingLockOrder)
    }

    @Test
    fun `accounts are locked in PostgreSQL's uuid order, which java's signed compareTo is not`() {
        val high = UUID.fromString("80000000-0000-7000-8000-000000000000")
        val low = UUID.fromString("7fffffff-ffff-7fff-bfff-ffffffffffff")
        accounts.put(high, GlAccountStatus.ACTIVE)
        accounts.put(low, GlAccountStatus.ACTIVE)
        val legs =
            listOf(
                PostingLeg(high, PostingSide.DEBIT, MonetaryAmount(BigDecimal("1.00"), "KES")),
                PostingLeg(low, PostingSide.CREDIT, MonetaryAmount(BigDecimal("1.00"), "KES")),
            )

        engine.post(request(), explicit(legs))

        assertEquals(listOf(high, low), listOf(high, low).sorted(), "java puts the high id first")
        assertEquals(
            listOf(low, high),
            accounts.postingLockOrder,
            "unsigned, as PostgreSQL's ORDER BY id (PST-19)",
        )
    }
}
