package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecision
import com.finaxis.platform.accounting.application.rates.ExchangeRateFilter
import com.finaxis.platform.accounting.application.rates.ExchangeRateStore
import com.finaxis.platform.accounting.application.rates.NewExchangeRate
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [JooqExchangeRateStore] against PostgreSQL as the application role (#444, `V53`): the round trip
 * of every column, the conditional decision a stale read cannot win, the supersession that leaves a
 * decision's evidence alone, the filtered newest-first page and the tenant predicate on every read.
 * The constraints themselves are
 * [com.finaxis.platform.accounting.schema.ExchangeRateSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqExchangeRateStoreIntegrationTests(
    private val store: ExchangeRateStore,
    dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a rate round-trips at its stored scale and is decided once`() {
        val organisation = organisation("rate-roundtrip")
        val inserted = inTransaction { store.insert(rate(organisation, "129.5")) }

        assertEquals(organisation, inserted.organisationId)
        assertEquals("USD", inserted.currencyCode)
        assertEquals("KES", inserted.functionalCurrencyCode)
        assertEquals(ExchangeRateType.DAILY, inserted.rateType)
        assertEquals(DATE, inserted.rateDate)
        assertEquals(BigDecimal("129.5000000000"), inserted.functionalPerUnitRate)
        assertEquals("MANUAL", inserted.source)
        assertEquals(ExchangeRateStatus.PENDING, inserted.status)
        assertEquals(MAKER, inserted.proposedBy)
        assertNull(inserted.decidedBy)
        assertNull(inserted.decisionReason)
        assertEquals(0L, inserted.rowVersion)
        assertEquals(inserted, store.findById(organisation, inserted.id))

        val rejected =
            inTransaction {
                val locked = assertNotNull(store.lockForDecision(organisation, inserted.id))
                store.decide(locked, decision(ExchangeRateStatus.REJECTED, "Wrong source"))
            }

        assertNotNull(rejected)
        assertEquals(ExchangeRateStatus.REJECTED, rejected.status)
        assertEquals(CHECKER, rejected.decidedBy)
        assertNotNull(rejected.decidedAt)
        assertEquals("Wrong source", rejected.decisionReason)
        assertEquals(1L, rejected.rowVersion)
        assertEquals(129.5.toBigDecimal().setScale(10), rejected.functionalPerUnitRate)
    }

    @Test
    fun `a decision from a stale read changes nothing`() {
        val organisation = organisation("rate-stale")
        val pending = inTransaction { store.insert(rate(organisation, "1.5")) }
        inTransaction { store.decide(pending, decision(ExchangeRateStatus.APPROVED)) }

        assertNull(inTransaction { store.decide(pending, decision(ExchangeRateStatus.APPROVED)) })
        val current = assertNotNull(store.findById(organisation, pending.id))
        assertEquals(1L, current.rowVersion)
    }

    @Test
    fun `a second pending rate for a key is refused by the index, another key is not`() {
        val organisation = organisation("rate-pending")
        inTransaction { store.insert(rate(organisation, "1.5")) }

        assertViolates("uq_exchange_rate_pending") {
            inTransaction { store.insert(rate(organisation, "1.6")) }
        }
        inTransaction { store.insert(rate(organisation, "1.6", date = DATE.plusDays(1))) }
        inTransaction { store.insert(rate(organisation, "1.6", type = ExchangeRateType.CLOSING)) }
        inTransaction { store.insert(rate(organisation, "1.6", currency = "EUR")) }
    }

    @Test
    fun `a correction supersedes the approved rate and keeps its evidence`() {
        val organisation = organisation("rate-supersede")
        val first = inTransaction { store.insert(rate(organisation, "1.5")) }
        val approved =
            assertNotNull(
                inTransaction { store.decide(first, decision(ExchangeRateStatus.APPROVED)) },
            )
        val correction = inTransaction { store.insert(rate(organisation, "1.6")) }

        val superseded =
            inTransaction {
                val earlier = assertNotNull(store.lockApprovedFor(correction))
                assertEquals(approved.id, earlier.id)
                assertTrue(store.supersede(earlier, correction, SECOND_CHECKER))
                assertNull(store.lockApprovedFor(correction), "no approved rate remains")
                store.decide(correction, decision(ExchangeRateStatus.APPROVED))
            }

        assertNotNull(superseded)
        val history = assertNotNull(store.findById(organisation, first.id))
        assertEquals(ExchangeRateStatus.SUPERSEDED, history.status)
        assertEquals(approved.decidedBy, history.decidedBy, "the original approval is kept")
        assertEquals(approved.decidedAt, history.decidedAt)
        assertEquals(correction.id, history.supersededByRateId)
        assertEquals(2L, history.rowVersion)
        assertEquals(
            ExchangeRateStatus.APPROVED,
            assertNotNull(store.findById(organisation, correction.id)).status,
        )
        assertEquals(
            false,
            inTransaction { store.supersede(approved, correction, SECOND_CHECKER) },
            "a supersession from a stale read changes nothing",
        )
    }

    @Test
    fun `an approved rate per key is unique`() {
        val organisation = organisation("rate-approved-unique")
        val first = inTransaction { store.insert(rate(organisation, "1.5")) }
        inTransaction { store.decide(first, decision(ExchangeRateStatus.APPROVED)) }
        val second = inTransaction { store.insert(rate(organisation, "1.6")) }

        assertViolates("uq_exchange_rate_approved") {
            inTransaction { store.decide(second, decision(ExchangeRateStatus.APPROVED)) }
        }
    }

    @Test
    fun `the list is newest first, filtered, paged and counted`() {
        val organisation = organisation("rate-list")
        val ids =
            (1..3).map {
                inTransaction {
                    store.insert(rate(organisation, "1.5", date = DATE.plusDays(it.toLong())))
                }.id
            }
        inTransaction { store.insert(rate(organisation, "2", currency = "EUR")) }
        val eur = ExchangeRateFilter(currencyCode = "EUR")
        val usd = ExchangeRateFilter(currencyCode = "USD")

        assertEquals(4L, store.count(organisation, ExchangeRateFilter()))
        assertEquals(3L, store.count(organisation, usd))
        assertEquals(1L, store.count(organisation, eur))
        assertEquals(ids.reversed(), store.list(organisation, usd, 0, 10).map { it.id })
        assertEquals(listOf(ids[1]), store.list(organisation, usd, 1, 1).map { it.id })
        assertEquals(emptyList(), store.list(organisation, usd, 3, 10))
        assertEquals(
            2L,
            store.count(
                organisation,
                usd.copy(rateDateFrom = DATE.plusDays(2), rateDateTo = DATE.plusDays(3)),
            ),
        )
        assertEquals(0L, store.count(organisation, usd.copy(status = ExchangeRateStatus.APPROVED)))
        assertEquals(
            0L,
            store.count(organisation, usd.copy(rateType = ExchangeRateType.CLOSING)),
        )
    }

    @Test
    fun `another tenant's rate reads as unknown and cannot be decided`() {
        val organisation = organisation("rate-isolated")
        val stranger = organisation("rate-stranger")
        val rate = inTransaction { store.insert(rate(organisation, "1.5")) }

        assertNull(store.findById(stranger, rate.id))
        assertNull(inTransaction { store.lockForDecision(stranger, rate.id) })
        assertEquals(0L, store.count(stranger, ExchangeRateFilter()))
        assertEquals(emptyList(), store.list(stranger, ExchangeRateFilter(), 0, 10))
        assertNull(
            inTransaction {
                store.decide(
                    rate.copy(organisationId = stranger),
                    decision(ExchangeRateStatus.APPROVED),
                )
            },
        )
    }

    @Test
    fun `a revocation takes only an approved rate out of force and keeps its approval`() {
        val organisation = organisation("rate-revoke")
        val pending = inTransaction { store.insert(rate(organisation, "1.5")) }
        assertNull(inTransaction { store.revoke(pending, SECOND_CHECKER, "Wrong") })
        val approved =
            assertNotNull(
                inTransaction { store.decide(pending, decision(ExchangeRateStatus.APPROVED)) },
            )

        val revoked =
            assertNotNull(inTransaction { store.revoke(approved, SECOND_CHECKER, "Wrong") })

        assertEquals(ExchangeRateStatus.REVOKED, revoked.status)
        assertEquals(SECOND_CHECKER, revoked.revokedBy)
        assertNotNull(revoked.revokedAt)
        assertEquals("Wrong", revoked.revocationReason)
        assertEquals(approved.decidedBy, revoked.decidedBy, "the approval is kept")
        assertNull(inTransaction { store.lockApprovedFor(pending) })
        assertNull(inTransaction { store.revoke(approved, SECOND_CHECKER, "Again") })
    }

    @Test
    fun `every write needs the caller's transaction`() {
        val organisation = organisation("rate-transaction")
        assertFailsWith<IllegalStateException> { store.insert(rate(organisation, "1.5")) }
        val rate = inTransaction { store.insert(rate(organisation, "1.5")) }
        assertFailsWith<IllegalStateException> { store.lockForDecision(organisation, rate.id) }
        assertFailsWith<IllegalStateException> { store.lockApprovedFor(rate) }
        assertFailsWith<IllegalStateException> {
            store.decide(rate, decision(ExchangeRateStatus.APPROVED))
        }
        assertFailsWith<IllegalStateException> { store.supersede(rate, rate, CHECKER) }
        assertFailsWith<IllegalStateException> { store.revoke(rate, CHECKER, "No") }
    }

    @Test
    fun `a decision never ends in a state that is not a decision`() {
        assertFailsWith<IllegalArgumentException> {
            ExchangeRateDecision(ExchangeRateStatus.PENDING, CHECKER, null)
        }
        assertFailsWith<IllegalArgumentException> {
            ExchangeRateDecision(ExchangeRateStatus.SUPERSEDED, CHECKER, null)
        }
        assertFailsWith<IllegalArgumentException> {
            ExchangeRateDecision(ExchangeRateStatus.REVOKED, CHECKER, null)
        }
    }

    private fun organisation(label: String): UUID = fixture.createTenant(label).organisationId

    private fun <T> inTransaction(block: () -> T): T {
        val result = mutableListOf<T>()
        transactions.executeWithoutResult { result += block() }
        return result.single()
    }

    private fun rate(
        organisation: UUID,
        value: String,
        currency: String = "USD",
        type: ExchangeRateType = ExchangeRateType.DAILY,
        date: LocalDate = DATE,
    ) = NewExchangeRate(organisation, currency, "KES", type, date, BigDecimal(value), MAKER)

    private fun decision(
        status: ExchangeRateStatus,
        reason: String? = null,
    ) = ExchangeRateDecision(status, CHECKER, reason)

    private companion object {
        val MAKER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val CHECKER: UUID = UUID.fromString("44444444-4444-4444-4444-444444444444")
        val SECOND_CHECKER: UUID = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val DATE: LocalDate = LocalDate.of(2026, 8, 31)
    }
}
