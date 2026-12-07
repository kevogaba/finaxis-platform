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
 * Retries, replays and correction lineage, driven with fakes (ADR 0023, issue #89): a retry gets
 * its receipt back, a different input is a conflict, a replay never re-validates state that could
 * have drifted, and a correction names a reversed target this tenant holds.
 *
 * Split out of [PostingEngineTests] (#405), over the shared [PostingEngineTestFixture].
 */
class PostingEngineReplayTests : PostingEngineTestFixture() {
    @Test
    fun `a retry with the same reference and fingerprint gets the existing receipt back`() {
        val first = engine.post(request(), explicit(legs()))
        journals.commitClaims()

        val second = engine.post(request(), explicit(legs()))

        assertEquals(first.journalEntryId, second.journalEntryId)
        assertEquals(first.journalReference, second.journalReference)
        assertEquals(1, journals.entries.size, "a retry writes no second journal")
        assertEquals(1, numbers.allocations, "a retry burns no gapless number")
        assertEquals(first.copy(replayed = true), second, "the retry says it replayed (#357)")
        assertTrue(!first.replayed, "a journal written by this call is not a replay")
    }

    @Test
    fun `the same reference with a different event or branch is a conflict not a replay`() {
        engine.post(request(), explicit(legs()))
        journals.commitClaims()

        val differentEvent =
            assertFailsWith<ConflictException> {
                engine.post(request(eventCode = "SAVINGS_WITHDRAWAL"), explicit(legs()))
            }
        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, differentEvent.code)

        // A caller may not claim a *different* branch than the one it authenticated under - the
        // context-mismatch test above covers that - but it may claim tenant level (no branch) when
        // it was made under one, and that is a materially different posting from the branch-scoped
        // original.
        val differentBranch =
            assertFailsWith<ConflictException> {
                engine.post(request(context = context.copy(branchId = null)), explicit(legs()))
            }
        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, differentBranch.code)

        assertEquals(1, journals.entries.size)
    }

    /**
     * The complement of the "different legs" test below: a rule-resolved posting - one whose
     * request carries [LedgerPostingRequest.financialFacts] - still gets amount-level conflict
     * detection, because the facts are the caller's own asserted amounts and are safe to
     * fingerprint before any rule ever runs. This is what closes the gap an earlier revision of
     * this change left open, where dropping the resolved legs from the fingerprint silently
     * dropped every amount with them.
     */
    @Test
    fun `a retry with a different financial fact amount is a conflict`() {
        engine.post(request(financialFacts = listOf(fact("PRINCIPAL", "500.00"))), explicit(legs()))
        journals.commitClaims()

        val failure =
            assertFailsWith<ConflictException> {
                engine.post(
                    request(financialFacts = listOf(fact("PRINCIPAL", "501.00"))),
                    explicit(legs()),
                )
            }

        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, failure.code)
        assertEquals(1, journals.entries.size)
    }

    /**
     * [com.finaxis.platform.accounting.domain.PostingRuleSelector] can route the same event code
     * through a different rule by product class, so a retry that only changes it must conflict
     * rather than replay - otherwise it would silently reuse a journal posted under a rule the
     * caller no longer asked for.
     */
    @Test
    fun `a retry with a different product class is a conflict`() {
        engine.post(request(productClass = "SAVINGS:REGULAR"), explicit(legs()))
        journals.commitClaims()

        val failure =
            assertFailsWith<ConflictException> {
                engine.post(request(productClass = "SAVINGS:PREMIUM"), explicit(legs()))
            }

        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, failure.code)
        assertEquals(1, journals.entries.size)
    }

    /**
     * The behaviour change ADR 0023 documents: the fingerprint no longer covers the resolved legs,
     * because covering them would require resolving a rule-backed posting's legs before the claim
     * - exactly the staleness issue #89 removes. A retry that differs only in the legs its provider
     * would now produce is indistinguishable from a faithful retry by the fingerprint alone, and
     * `replay` never asks the provider for legs at all, so the second call's legs are never even
     * looked at.
     */
    @Test
    fun `a retry with different legs from the same provider still replays`() {
        val first = engine.post(request(), explicit(legs()))
        journals.commitClaims()

        val second = engine.post(request(), explicit(legs(amount = "250.00")))

        assertEquals(first.journalEntryId, second.journalEntryId)
        assertEquals(1, journals.entries.size, "the second call's legs were never written")
    }

    // ---- issue #89: a replay never re-validates state that could have drifted -----------------

    @Test
    fun `a retry replays even after the period has since closed`() {
        val first = engine.post(request(), explicit(legs()))
        journals.commitClaims()
        periods.locked = snapshot(FiscalPeriodStatus.CLOSED)

        val second = engine.post(request(), explicit(legs()))

        assertEquals(first.journalEntryId, second.journalEntryId)
    }

    @Test
    fun `a retry replays even after the organisation has since been suspended`() {
        val first = engine.post(request(), explicit(legs()))
        journals.commitClaims()
        tenants.organisationPostable = false

        val second = engine.post(request(), explicit(legs()))

        assertEquals(first.journalEntryId, second.journalEntryId)
    }

    @Test
    fun `a retry replays even after an account has since been deactivated`() {
        val first = engine.post(request(), explicit(legs()))
        journals.commitClaims()
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.INACTIVE)

        val second = engine.post(request(), explicit(legs()))

        assertEquals(first.journalEntryId, second.journalEntryId)
    }

    @Test
    fun `a retry replays even when the leg provider would now throw`() {
        // The rule-resolution failure mode issue #89 point 6 describes: a retroactive supersession
        // or backdated retirement can make the resolver refuse to resolve the same event it once
        // did. A replay must not call the provider at all, so it cannot be affected.
        val first = engine.post(request(), explicit(legs()))
        journals.commitClaims()
        val throwingProvider =
            LegProvider { error("the resolver would refuse to resolve this event now") }

        val second = engine.post(request(), throwingProvider)

        assertEquals(first.journalEntryId, second.journalEntryId)
    }

    // ---- issue #89: correction lineage -----------------------------------------------------

    @Test
    fun `a correction naming a target this tenant does not hold is refused`() {
        val failure =
            assertFailsWith<ResourceNotFoundException> {
                engine.post(request(correctsPostingRequestId = uuidV7()), explicit(legs()))
            }

        assertEquals(PostingErrorCodes.CORRECTION_TARGET_NOT_FOUND, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a correction naming a target that was never reversed is refused`() {
        val original = engine.post(request(), explicit(legs()))
        journals.commitClaims()

        val failure =
            assertFailsWith<ConflictException> {
                engine.post(
                    request(
                        source = SOURCE_2,
                        correctsPostingRequestId = original.postingRequestId,
                    ),
                    explicit(legs()),
                )
            }

        assertEquals(PostingErrorCodes.CORRECTION_TARGET_NOT_REVERSED, failure.code)
    }

    @Test
    fun `a correction naming a reversed target succeeds`() {
        val original = engine.post(request(), explicit(legs()))
        journals.commitClaims()
        journals.reversedJournalIds += original.journalEntryId

        val correction =
            engine.post(
                request(source = SOURCE_2, correctsPostingRequestId = original.postingRequestId),
                explicit(legs()),
            )

        assertEquals(2, journals.entries.size)
        assertEquals(
            original.postingRequestId,
            journals.requests
                .single { it.sourceReference == SOURCE_2.idempotencyKey }
                .correctsPostingRequestId,
        )
        assertNotNull(correction)
    }

    @Test
    fun `a second replacement of a replaced request is refused by name, its winner replays`() {
        val original = engine.post(request(), explicit(legs()))
        journals.commitClaims()
        journals.reversedJournalIds += original.journalEntryId
        val winner =
            engine.post(
                request(source = SOURCE_2, correctsPostingRequestId = original.postingRequestId),
                explicit(legs()),
            )
        journals.commitClaims()

        val failure =
            assertFailsWith<ConflictException> {
                engine.post(
                    request(
                        source = SOURCE_2.copy(idempotencyKey = "dep-3"),
                        correctsPostingRequestId = original.postingRequestId,
                    ),
                    explicit(legs()),
                )
            }
        val retried =
            engine.post(
                request(source = SOURCE_2, correctsPostingRequestId = original.postingRequestId),
                explicit(legs()),
            )

        assertEquals(PostingErrorCodes.CORRECTION_ALREADY_REPLACED, failure.code)
        assertEquals(winner.copy(replayed = true), retried)
    }
}
