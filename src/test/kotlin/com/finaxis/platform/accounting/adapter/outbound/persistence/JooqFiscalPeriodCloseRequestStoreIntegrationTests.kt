package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestDecision
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStatus
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStore
import com.finaxis.platform.accounting.application.NewFiscalPeriodCloseRequest
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [JooqFiscalPeriodCloseRequestStore] against PostgreSQL as the application role (#379, `V47`):
 * the round trip of every column, the conditional decision a stale read cannot win, the bounded
 * newest-first page, and the tenant predicate on every read. The constraints themselves are
 * [com.finaxis.platform.accounting.schema.FiscalPeriodCloseRequestSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqFiscalPeriodCloseRequestStoreIntegrationTests(
    private val store: FiscalPeriodCloseRequestStore,
    dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a request round-trips, and is the period's pending one until it is decided`() {
        val period = period("close-request-roundtrip")
        val inserted = inTransaction { store.insert(request(period, closeBeforePeriodEnd = true)) }

        assertEquals(period, inserted.period)
        assertEquals(FiscalPeriodCloseRequestStatus.PENDING, inserted.status)
        assertEquals(true, inserted.closeBeforePeriodEnd)
        assertEquals(REASON, inserted.requestReason)
        assertEquals(MAKER, inserted.requestedBy)
        assertNull(inserted.decidedBy)
        assertNull(inserted.decidedAt)
        assertNull(inserted.decisionReason)
        assertEquals(0L, inserted.rowVersion)
        assertEquals(inserted, store.findPending(period))
        assertEquals(inserted, store.findById(period.organisationId, inserted.id))

        val rejected =
            inTransaction {
                val locked = store.lockForDecision(period.organisationId, inserted.id)
                assertNotNull(locked)
                store.decide(locked, decision(FiscalPeriodCloseRequestStatus.REJECTED, "Not yet"))
            }

        assertNotNull(rejected)
        assertEquals(FiscalPeriodCloseRequestStatus.REJECTED, rejected.status)
        assertEquals(CHECKER, rejected.decidedBy)
        assertNotNull(rejected.decidedAt)
        assertEquals("Not yet", rejected.decisionReason)
        assertEquals(1L, rejected.rowVersion)
        assertNull(store.findPending(period), "a decided request is no longer pending")
        assertEquals(rejected, store.findById(period.organisationId, inserted.id))
    }

    @Test
    fun `a decision from a stale read changes nothing`() {
        val period = period("close-request-stale")
        val pending = inTransaction { store.insert(request(period)) }
        inTransaction { store.decide(pending, decision(FiscalPeriodCloseRequestStatus.APPROVED)) }

        // The same snapshot again: no longer PENDING, no longer at row version 0.
        assertNull(
            inTransaction {
                store.decide(pending, decision(FiscalPeriodCloseRequestStatus.APPROVED))
            },
        )
        val current = assertNotNull(store.findById(period.organisationId, pending.id))
        assertEquals(FiscalPeriodCloseRequestStatus.APPROVED, current.status)
        assertEquals(1L, current.rowVersion)
    }

    @Test
    fun `a second pending request for the period is refused by the index`() {
        val period = period("close-request-second")
        inTransaction { store.insert(request(period)) }
        assertViolates("uq_fiscal_period_close_request_pending") {
            inTransaction { store.insert(request(period)) }
        }
    }

    @Test
    fun `the requester withdraws, and the period can be asked about again`() {
        val period = period("close-request-withdraw")
        val first = inTransaction { store.insert(request(period)) }
        val withdrawn =
            inTransaction {
                store.decide(
                    first,
                    FiscalPeriodCloseRequestDecision(
                        FiscalPeriodCloseRequestStatus.WITHDRAWN,
                        MAKER,
                        null,
                    ),
                )
            }
        assertEquals(FiscalPeriodCloseRequestStatus.WITHDRAWN, withdrawn?.status)
        val second = inTransaction { store.insert(request(period)) }
        assertEquals(second, store.findPending(period))
    }

    @Test
    fun `the history is newest first, paged and counted per period`() {
        val period = period("close-request-history")
        val other = period("close-request-history-other")
        val ids =
            (1..3).map {
                val pending = inTransaction { store.insert(request(period)) }
                inTransaction {
                    store.decide(
                        pending,
                        FiscalPeriodCloseRequestDecision(
                            FiscalPeriodCloseRequestStatus.WITHDRAWN,
                            MAKER,
                            null,
                        ),
                    )
                }
                pending.id
            }
        inTransaction { store.insert(request(other)) }

        assertEquals(3L, store.countForPeriod(period))
        assertEquals(ids.reversed(), store.listForPeriod(period, 0, 10).map { it.id })
        assertEquals(listOf(ids[1]), store.listForPeriod(period, 1, 1).map { it.id })
        assertEquals(emptyList(), store.listForPeriod(period, 3, 10))
    }

    @Test
    fun `another tenant's request reads as unknown`() {
        val period = period("close-request-isolated")
        val stranger = period("close-request-stranger")
        val request = inTransaction { store.insert(request(period)) }

        assertNull(store.findById(stranger.organisationId, request.id))
        assertNull(inTransaction { store.lockForDecision(stranger.organisationId, request.id) })
        val crossed = FiscalPeriodKey(stranger.organisationId, period.fiscalPeriodId)
        assertNull(store.findPending(crossed))
        assertEquals(0L, store.countForPeriod(crossed))
        assertEquals(emptyList(), store.listForPeriod(crossed, 0, 10))
        assertNull(
            inTransaction {
                store.decide(
                    request.copy(period = crossed),
                    decision(FiscalPeriodCloseRequestStatus.APPROVED),
                )
            },
            "a decision names its tenant, so another tenant's id updates nothing",
        )
    }

    @Test
    fun `every write needs the caller's transaction`() {
        val period = period("close-request-transaction")
        assertFailsWith<IllegalStateException> { store.insert(request(period)) }
        val pending = inTransaction { store.insert(request(period)) }
        assertFailsWith<IllegalStateException> {
            store.lockForDecision(period.organisationId, pending.id)
        }
        assertFailsWith<IllegalStateException> {
            store.decide(pending, decision(FiscalPeriodCloseRequestStatus.APPROVED))
        }
    }

    @Test
    fun `a decision never leaves a request pending`() {
        assertFailsWith<IllegalArgumentException> {
            FiscalPeriodCloseRequestDecision(FiscalPeriodCloseRequestStatus.PENDING, CHECKER, null)
        }
    }

    private fun period(label: String): FiscalPeriodKey =
        fixture.createTenant(label).let { FiscalPeriodKey(it.organisationId, it.fiscalPeriodId) }

    private fun <T> inTransaction(block: () -> T): T {
        val result = mutableListOf<T>()
        transactions.executeWithoutResult { result += block() }
        return result.single()
    }

    private fun request(
        period: FiscalPeriodKey,
        closeBeforePeriodEnd: Boolean = false,
    ) = NewFiscalPeriodCloseRequest(period, closeBeforePeriodEnd, REASON, MAKER)

    private fun decision(
        status: FiscalPeriodCloseRequestStatus,
        reason: String? = null,
    ) = FiscalPeriodCloseRequestDecision(status, CHECKER, reason)

    private companion object {
        val MAKER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val CHECKER: UUID = UUID.fromString("44444444-4444-4444-4444-444444444444")
        const val REASON = "Month-end close"
    }
}
