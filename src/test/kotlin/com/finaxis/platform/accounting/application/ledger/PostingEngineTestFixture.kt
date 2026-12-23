package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.PostingPeriodResolver
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.port.outbound.PostingMetadataLookup
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.accounting.support.PermissiveSnapshots
import com.finaxis.platform.accounting.support.PostingLockJournal
import com.finaxis.platform.accounting.support.RecordingFunctionalCurrencyLock
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.tck.TestObservationRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertTrue

/**
 * The engine, its in-memory ports and the request builders every `PostingEngine*Tests` class
 * drives, so the classes split out of [PostingEngineTests] (#405) share one set rather than copies.
 *
 * Each test gets a fresh instance, as JUnit creates one per test: the fakes in
 * `PostingEngineFakes.kt` are stateful, and nothing here is shared between tests.
 */
open class PostingEngineTestFixture {
    internal val context = AccountingContext(ORGANISATION_ID, BRANCH_ID, ACTOR_ID, "corr-1")
    internal val breakGlass = PermissiveGuard()
    private val contextLookup = FakeContextLookup(context)
    internal var ambientRequestId: String? = REQUEST_ID
    private val metadata = PostingMetadataLookup { ambientRequestId }

    // One journal, shared by all three lock-taking fakes, so the order they were taken in is a
    // recorded fact rather than something inferred from three unrelated counters.
    internal val lockJournal = PostingLockJournal()
    internal val currencyLock = RecordingFunctionalCurrencyLock(lockJournal)
    internal val tenants = FakeTenantLookup()
    internal val periods = FakeFiscalPeriodStateStore(lockJournal)
    internal val accounts = FakeGlAccountStore(lockJournal)
    internal val journals = FakeJournalStore()
    internal val numbers = FakeNumberAllocator()
    private val clock = Clock.fixed(NOW, ZoneOffset.UTC)
    internal val meters = SimpleMeterRegistry()
    internal val observations = TestObservationRegistry.create()
    internal val telemetry = AccountingTelemetry(meters, observations)
    internal val rateReader = FakeExchangeRateCheckReader()
    internal val engine =
        PostingEngine(
            contextLookup,
            metadata,
            tenants,
            currencyLock,
            PostingPeriodResolver(
                periods,
                FakeBusinessDateLookup(),
                AccountingControls(
                    breakGlass,
                    NoAmbientContext,
                    AuditService(NoAuditRepository(), clock),
                ),
                AuditService(NoAuditRepository(), clock),
                clock,
            ),
            accounts,
            journals,
            journals,
            numbers,
            clock,
            PermissiveSnapshots(),
            DeclaredRateChecks(rateReader, FakeBusinessDateLookup(), telemetry),
            InterBranchGate(PermissiveGuard(), accounts),
            telemetry,
        )

    @BeforeEach
    fun inTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true)
        accounts.put(DEBIT_ACCOUNT, GlAccountStatus.ACTIVE)
        accounts.put(CREDIT_ACCOUNT, GlAccountStatus.ACTIVE)
    }

    @AfterEach
    fun clearTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(false)
    }

    internal fun assertNothingWritten() {
        assertTrue(journals.entries.isEmpty(), "no header may survive a refusal")
        assertTrue(journals.lines.isEmpty(), "no line may survive a refusal")
        assertTrue(
            journals.requests.none { it.status == PostingRequestStatus.POSTED },
            "no request may be committed as posted after a refusal",
        )
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    internal fun request(
        context: AccountingContext = this.context,
        source: AccountingSourceReference = SOURCE_1,
        eventCode: String = "SAVINGS_DEPOSIT",
        narrative: String? = null,
        correctsPostingRequestId: UUID? = null,
        financialFacts: List<FinancialFact> = emptyList(),
        productClass: String? = null,
    ) = LedgerPostingRequest(
        context = context,
        source = source,
        eventCode = eventCode,
        entryType = JournalEntryType.STANDARD,
        narrative = narrative,
        correctsPostingRequestId = correctsPostingRequestId,
        financialFacts = financialFacts,
        productClass = productClass,
    )

    /** An OPENING journal, which only the accounting module may post (ADR 0061 D5, #520). */
    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    internal fun openingRequest(
        dates: PostingDateRequest = PostingDateRequest(),
        counterpartBranchIds: Set<UUID> = emptySet(),
        source: AccountingSourceReference = OPENING_SOURCE,
    ) = LedgerPostingRequest(
        context = context,
        source = source,
        eventCode = "OPENING_BALANCE",
        entryType = JournalEntryType.OPENING,
        dates = dates,
        counterpartBranchIds = counterpartBranchIds,
    )

    internal fun fact(
        code: String,
        amount: String,
    ) = FinancialFact(code, MonetaryAmount(BigDecimal(amount), "KES"))

    internal fun explicit(legs: List<PostingLeg>) = LegProvider { ResolvedLegs(legs, null) }

    internal fun legs(
        amount: String = "100.00",
        credit: String = amount,
        currency: String = "KES",
    ) = listOf(
        PostingLeg(DEBIT_ACCOUNT, PostingSide.DEBIT, MonetaryAmount(BigDecimal(amount), currency)),
        PostingLeg(
            CREDIT_ACCOUNT,
            PostingSide.CREDIT,
            MonetaryAmount(BigDecimal(credit), currency),
        ),
    )

    internal fun snapshot(status: FiscalPeriodStatus) =
        FiscalPeriodSnapshot(
            FiscalPeriodKey(ORGANISATION_ID, PERIOD_ID),
            TODAY.withDayOfMonth(1),
            TODAY.withDayOfMonth(TODAY.lengthOfMonth()),
            status,
        )

    internal inner class FakeFiscalPeriodStateStore(
        private val journal: PostingLockJournal,
    ) : FiscalPeriodStateStore {
        var covering: FiscalPeriodSnapshot? = snapshot(FiscalPeriodStatus.OPEN)
        var locked: FiscalPeriodSnapshot? = snapshot(FiscalPeriodStatus.OPEN)
        var lockRequests = 0

        override fun findById(key: FiscalPeriodKey) = covering

        override fun findCovering(
            organisationId: UUID,
            postingDate: LocalDate,
        ) = covering

        override fun lockCoveringForPosting(
            organisationId: UUID,
            postingDate: LocalDate,
        ): FiscalPeriodSnapshot? {
            lockRequests++
            journal.record(PostingLockJournal.PERIOD)
            return locked
        }

        override fun lockForStateChange(key: FiscalPeriodKey) = locked

        override fun updateStatus(
            key: FiscalPeriodKey,
            newStatus: FiscalPeriodStatus,
            actorId: UUID,
            reason: String?,
        ) = true
    }

    internal companion object {
        val ORGANISATION_ID: UUID = uuidV7()
        val BRANCH_ID: UUID = uuidV7()
        val ACTOR_ID: UUID = uuidV7()
        val PERIOD_ID: UUID = uuidV7()
        val SOURCE_ID: UUID = uuidV7()
        val DEBIT_ACCOUNT: UUID = uuidV7()
        val CREDIT_ACCOUNT: UUID = uuidV7()
        val TODAY: LocalDate = LocalDate.of(2026, 8, 15)
        val NOW: Instant = Instant.parse("2026-08-15T10:00:00Z")
        const val REQUEST_ID = "req-7f3a"
        val SOURCE_1 = AccountingSourceReference("savings", "SAVINGS_DEPOSIT", SOURCE_ID, "dep-1")
        val SOURCE_2 = AccountingSourceReference("savings", "SAVINGS_DEPOSIT", SOURCE_ID, "dep-2")
        val OPENING_SOURCE =
            AccountingSourceReference("accounting", "OPENING_BALANCE", uuidV7(), "open-1")
    }
}
