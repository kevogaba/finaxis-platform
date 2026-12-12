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
 * Engine decision logic, driven with fakes so every refusal is testable without a database.
 *
 * The real `PostingPeriodResolver` is used over faked ports rather than faked itself, so the
 * period protocol the engine depends on is exercised as it will run. What the database enforces -
 * constraints, locks, the verification read against real rows - is `PostingEngineIntegrationTests`.
 *
 * Since issue #89 (ADR 0023) the claim comes before validation, so [assertNothingWritten] checks
 * for no *committed* effect - no journal, no posted request - rather than no row at all: a request
 * this transaction claimed and then refused still leaves a `PENDING` row in [FakeJournalStore],
 * exactly as a real `posting_request` insert would exist until the surrounding transaction rolls
 * back. The fake cannot model the rollback itself, only its outcome.
 *
 * This class holds what a posting writes and the refusals before it is written; the rest of the
 * original suite is in [PostingEngineLockingTests], [PostingEngineReplayTests] and
 * [PostingEngineVerificationTests], over the shared [PostingEngineTestFixture].
 */
class PostingEngineTests : PostingEngineTestFixture() {
    @Test
    fun `a balanced posting writes request header and lines and returns the receipt`() {
        val receipt = engine.post(request(), explicit(legs()))

        assertEquals(1, journals.requests.size)
        val header = journals.entries.single()
        assertEquals(receipt.journalEntryId, journals.entryIds.single())
        assertEquals(JournalEntryType.STANDARD, header.entryType)
        assertEquals(BigDecimal("100.000000"), header.totalDebitFunctional)
        assertEquals(BigDecimal("100.000000"), header.totalCreditFunctional)
        assertEquals(2, header.lineCount)
        assertEquals(PERIOD_ID, header.fiscalPeriodId)
        assertEquals(TODAY, header.dates.postingDate)
        assertEquals(listOf(1, 2), journals.lines.map { it.lineNumber })
        assertEquals(BigDecimal.ONE, journals.lines.first().exchangeRate)
        assertEquals("savings", journals.lines.first().sourceModule)
        assertEquals("1", receipt.journalReference)
        assertEquals(TODAY, receipt.businessDate)
        assertEquals(NOW, receipt.postedAt)
        assertEquals(PostingRequestStatus.POSTED, journals.requests.single().status)
    }

    @Test
    fun `the ambient request id is recorded on the claim as lineage`() {
        engine.post(request(), explicit(legs()))

        assertEquals(REQUEST_ID, journals.requests.single().requestId)
    }

    @Test
    fun `a posting with no ambient request records no request id`() {
        // A JobRunr job or a broker listener posts with no request behind it. The column is
        // nullable for exactly this case, so the engine records null rather than inventing one.
        ambientRequestId = null

        engine.post(request(), explicit(legs()))

        assertNull(journals.requests.single().requestId)
    }

    @Test
    fun `the request id is ambient while the correlation id is the caller's assertion`() {
        // The two lineage columns come from different places on purpose: a caller may correlate a
        // posting with its own work, but nothing about a product module knows the id of the HTTP
        // request in flight - so the engine observes that rather than asking for it.
        ambientRequestId = "req-other"

        engine.post(request(), explicit(legs()))

        val claim = journals.requests.single()
        assertEquals("corr-1", claim.correlationId, "the caller's context supplied this")
        assertEquals("req-other", claim.requestId, "the ambient request supplied this")
    }

    @Test
    fun `the rule version is recorded when the request is marked posted`() {
        val versionId = uuidV7()

        engine.post(request()) { dates -> ResolvedLegs(legs(), versionId) }

        assertEquals(versionId, journals.requests.single().postingRuleVersionId)
    }

    @Test
    fun `the legs are asked for only after the period is locked and validated`() {
        // A rule-resolved posting cannot know its legs until the posting date - and so the rule
        // version in force - is resolved. The provider receives the resolved, locked period's
        // dates, and is never called at all for a request that turns out to replay one already
        // posted.
        var seen: LocalDate? = null
        engine.post(request()) { dates ->
            seen = dates.postingDate
            ResolvedLegs(legs(), null)
        }

        assertEquals(TODAY, seen)
        assertTrue(periods.lockRequests > 0, "the period must be locked before legs are resolved")
    }

    @Test
    fun `an unbalanced set commits nothing`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legs(credit = "99.00")))
            }

        assertEquals(PostingErrorCodes.UNBALANCED_POSTING, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `fewer than two legs is unbalanced by definition`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legs().take(1)))
            }

        assertEquals(PostingErrorCodes.UNBALANCED_POSTING, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a leg in another currency is refused rather than converted at a rate of one`() {
        // Both accounts hold KES (ADR 0050 decision 2), so a USD leg on them is in the wrong
        // currency whatever its rate; the engine refuses it before it converts anything.
        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legs(currency = "USD")))
            }

        assertEquals(PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `an inactive unknown or header account is not postable`() {
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.INACTIVE)
        val inactive =
            assertFailsWith<InvalidOperationException> { engine.post(request(), explicit(legs())) }
        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, inactive.code)

        accounts.remove(DEBIT_ACCOUNT)
        val unknown =
            assertFailsWith<InvalidOperationException> { engine.post(request(), explicit(legs())) }
        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, unknown.code)

        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE, AccountUsage.HEADER)
        val header =
            assertFailsWith<InvalidOperationException> { engine.post(request(), explicit(legs())) }
        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, header.code)

        assertNothingWritten()
    }

    @Test
    fun `a closed period commits nothing`() {
        periods.locked = snapshot(FiscalPeriodStatus.CLOSED)

        val failure =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }

        assertEquals(PostingErrorCodes.PERIOD_CLOSED, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `a context naming another tenant actor or branch is refused before anything is read`() {
        listOf(
            context.copy(organisationId = uuidV7()),
            context.copy(actorId = uuidV7()),
            context.copy(branchId = uuidV7()),
        ).forEach { claimed ->
            val failure =
                assertFailsWith<ForbiddenOperationException> {
                    engine.post(request(context = claimed), explicit(legs()))
                }
            assertEquals(PostingErrorCodes.CONTEXT_MISMATCH, failure.code)
        }
        assertTrue(periods.lockRequests == 0, "no period was touched")
        assertNothingWritten()
        assertTrue(journals.requests.isEmpty(), "the source reference was never even claimed")
    }

    @Test
    fun `a branch-less claim is accepted when the request was made under a branch`() {
        // The caller may post at tenant level from a branch session; it may not name a branch the
        // session is not in.
        engine.post(request(context = context.copy(branchId = null)), explicit(legs()))

        assertNull(journals.entries.single().branchId)
    }

    @Test
    fun `a tenant or branch that does not permit financial activity is refused`() {
        tenants.organisationPostable = false
        val organisation =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }
        assertEquals(PostingErrorCodes.ORGANISATION_NOT_POSTABLE, organisation.code)

        tenants.organisationPostable = true
        tenants.branchPostable = false
        val branch =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }
        assertEquals(PostingErrorCodes.BRANCH_NOT_POSTABLE, branch.code)

        assertNothingWritten()
    }

    @Test
    fun `a tenant without a functional currency cannot post`() {
        tenants.functionalCurrency = null

        val failure =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }

        assertEquals(PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE, failure.code)
        assertNothingWritten()
        assertTrue(
            journals.requests.isEmpty(),
            "the functional currency builds the claim itself, so it is checked before the claim " +
                "is even attempted",
        )
    }

    @Test
    fun `a tenant without a JOURNAL sequence fails loudly rather than numbering elsewhere`() {
        numbers.next = null

        val failure =
            assertFailsWith<ConflictException> { engine.post(request(), explicit(legs())) }

        assertEquals(PostingErrorCodes.JOURNAL_SEQUENCE_MISSING, failure.code)
        assertTrue(journals.entries.isEmpty(), "no header may be written without a number")
    }

    @Test
    fun `request text its columns cannot store is refused by name before the claim`() {
        val emoji = "\uD83D\uDE00"
        val oversized =
            listOf(
                "source module" to request(source = SOURCE_1.copy(sourceModule = "Savings")),
                "source type" to request(source = SOURCE_1.copy(sourceType = "savings deposit")),
                "source reference" to
                    request(source = SOURCE_1.copy(idempotencyKey = emoji.repeat(201))),
                "source reference" to request(source = SOURCE_1.copy(idempotencyKey = "")),
                "source reference" to request(source = SOURCE_1.copy(idempotencyKey = "   ")),
                "event code" to request(eventCode = "E".repeat(65)),
                "narrative" to request(narrative = emoji.repeat(501)),
            )
        oversized.forEach { (field, request) ->
            val failure =
                assertFailsWith<InvalidRequestException>(field) {
                    engine.post(request, explicit(legs()))
                }
            assertEquals(PostingErrorCodes.POSTING_REQUEST_FIELD_INVALID, failure.code, field)
            assertTrue(failure.message.orEmpty().contains(field), "${failure.message}")
        }
        assertTrue(journals.requests.isEmpty(), "no refused request reaches the claim")
    }

    @Test
    fun `text at its column bounds still posts, measured in characters as PostgreSQL does`() {
        val emoji = "\uD83D\uDE00"
        val atBounds =
            listOf(
                request(source = SOURCE_1.copy(idempotencyKey = emoji.repeat(200))),
                request(source = SOURCE_2.copy(idempotencyKey = "\t"), eventCode = "E".repeat(64)),
                request(
                    source = SOURCE_1.copy(idempotencyKey = "x", sourceModule = "m".repeat(64)),
                    narrative = emoji.repeat(500),
                ),
            )

        atBounds.forEach { engine.post(it, explicit(legs())) }

        assertEquals(3, journals.entries.size)
    }

    @Test
    fun `balanced legs whose total the header cannot store are refused before any row`() {
        val half = "60000000000000000.00"
        val legs =
            listOf(DEBIT_ACCOUNT to PostingSide.DEBIT, CREDIT_ACCOUNT to PostingSide.CREDIT)
                .flatMap { (account, side) ->
                    List(2) { PostingLeg(account, side, MonetaryAmount(BigDecimal(half), "KES")) }
                }

        val failure =
            assertFailsWith<InvalidOperationException> {
                engine.post(request(), explicit(legs))
            }

        assertEquals(PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE, failure.code)
        assertNothingWritten()
    }

    @Test
    fun `posting outside a transaction is a caller defect`() {
        TransactionSynchronizationManager.setActualTransactionActive(false)

        assertFailsWith<IllegalStateException> { engine.post(request(), explicit(legs())) }
        assertNothingWritten()
    }

    @Test
    fun `the fingerprint and lineage are persisted on the request`() {
        engine.post(request(narrative = "Counter deposit"), explicit(legs()))

        val stored = journals.requests.single()
        assertEquals("savings", stored.sourceModule)
        assertEquals("SAVINGS_DEPOSIT", stored.sourceEntityType)
        assertEquals("dep-1", stored.sourceReference)
        assertEquals("SAVINGS_DEPOSIT", stored.eventCode)
        assertEquals("Counter deposit", stored.narrative)
        assertEquals("corr-1", stored.correlationId)
        assertTrue(Regex("^[0-9a-f]{64}$").matches(stored.fingerprint))
        assertNotNull(stored.postedAt)
    }
}
