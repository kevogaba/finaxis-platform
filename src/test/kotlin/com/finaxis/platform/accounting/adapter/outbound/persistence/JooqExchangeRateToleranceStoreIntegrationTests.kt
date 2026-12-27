package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceDecision
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceStore
import com.finaxis.platform.accounting.application.rates.NewExchangeRateTolerance
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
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
import kotlin.test.assertTrue

/**
 * [JooqExchangeRateToleranceStore] against PostgreSQL as the application role (#444, `V53`): the
 * round trip of the tenant default and of an override, the scope a lock and a unique index read
 * (a null currency is one value), the conditional decision and retirement, and the tenant
 * predicate. The constraints are
 * [com.finaxis.platform.accounting.schema.ExchangeRateSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqExchangeRateToleranceStoreIntegrationTests(
    private val store: ExchangeRateToleranceStore,
    dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `the tenant default and an override round-trip and are decided once`() {
        val organisation = organisation("tolerance-roundtrip")
        val default = inTransaction { store.insert(tolerance(organisation, null, 250, 3)) }
        val override = inTransaction { store.insert(tolerance(organisation, "USD", 50)) }

        assertNull(default.currencyCode)
        assertEquals(250, default.toleranceBps)
        assertEquals(3, default.maxRateAgeDays)
        assertEquals(ExchangeRateToleranceStatus.PENDING, default.status)
        assertEquals("USD", override.currencyCode)
        assertEquals(0, override.maxRateAgeDays)
        assertNull(default.retiredBy)
        assertEquals(default, store.findById(organisation, default.id))

        val approved =
            inTransaction {
                val locked = assertNotNull(store.lockForDecision(organisation, default.id))
                store.decide(locked, decision(ExchangeRateToleranceStatus.APPROVED))
            }

        assertNotNull(approved)
        assertEquals(ExchangeRateToleranceStatus.APPROVED, approved.status)
        assertEquals(CHECKER, approved.decidedBy)
        assertEquals(1L, approved.rowVersion)
        assertNull(
            inTransaction { store.decide(default, decision(ExchangeRateToleranceStatus.APPROVED)) },
        )
    }

    @Test
    fun `a scope has one pending and one approved row, the null currency being one scope`() {
        val organisation = organisation("tolerance-scope")
        inTransaction { store.insert(tolerance(organisation, null, 100)) }
        inTransaction { store.insert(tolerance(organisation, "USD", 100)) }

        assertViolates("uq_exchange_rate_tolerance_pending") {
            inTransaction { store.insert(tolerance(organisation, null, 200)) }
        }
        assertViolates("uq_exchange_rate_tolerance_pending") {
            inTransaction { store.insert(tolerance(organisation, "USD", 200)) }
        }
    }

    @Test
    fun `lockApproved finds the approved row of the scope and retire ends it`() {
        val organisation = organisation("tolerance-retire")
        val default = inTransaction { store.insert(tolerance(organisation, null, 100)) }
        val override = inTransaction { store.insert(tolerance(organisation, "USD", 100)) }
        inTransaction { store.decide(default, decision(ExchangeRateToleranceStatus.APPROVED)) }
        inTransaction { store.decide(override, decision(ExchangeRateToleranceStatus.APPROVED)) }

        inTransaction {
            val locked = assertNotNull(store.lockApproved(organisation, null))
            assertEquals(default.id, locked.id)
            assertTrue(store.retire(locked, SECOND_CHECKER, "Unused"))
            assertNull(store.lockApproved(organisation, null))
        }

        val retired = assertNotNull(store.findById(organisation, default.id))
        assertEquals(ExchangeRateToleranceStatus.RETIRED, retired.status)
        assertEquals(SECOND_CHECKER, retired.retiredBy)
        assertNotNull(retired.retiredAt)
        assertEquals("Unused", retired.retirementReason)
        assertEquals(CHECKER, retired.decidedBy, "the approval is kept")
        assertEquals(
            override.id,
            inTransaction { assertNotNull(store.lockApproved(organisation, "USD")) }.id,
            "another scope is untouched",
        )
        assertEquals(
            false,
            inTransaction { store.retire(assertNotNull(retired), SECOND_CHECKER, null) },
            "a retirement from a stale read changes nothing",
        )
    }

    @Test
    fun `the list is newest first, filtered by status, paged and counted`() {
        val organisation = organisation("tolerance-list")
        val first = inTransaction { store.insert(tolerance(organisation, null, 100)) }
        val second = inTransaction { store.insert(tolerance(organisation, "USD", 100)) }
        inTransaction { store.decide(first, decision(ExchangeRateToleranceStatus.APPROVED)) }

        assertEquals(2L, store.count(organisation, null))
        assertEquals(
            1L,
            store.count(organisation, ExchangeRateToleranceStatus.APPROVED),
        )
        assertEquals(
            listOf(second.id, first.id),
            store.list(organisation, null, 0, 10).map { it.id },
        )
        assertEquals(listOf(first.id), store.list(organisation, null, 1, 1).map { it.id })
        assertEquals(
            listOf(first.id),
            store.list(organisation, ExchangeRateToleranceStatus.APPROVED, 0, 10).map { it.id },
        )
    }

    @Test
    fun `another tenant's tolerance reads as unknown and cannot be touched`() {
        val organisation = organisation("tolerance-isolated")
        val stranger = organisation("tolerance-stranger")
        val row = inTransaction { store.insert(tolerance(organisation, null, 100)) }

        assertNull(store.findById(stranger, row.id))
        assertNull(inTransaction { store.lockForDecision(stranger, row.id) })
        assertNull(inTransaction { store.lockApproved(stranger, null) })
        assertEquals(0L, store.count(stranger, null))
        assertEquals(emptyList(), store.list(stranger, null, 0, 10))
        assertNull(
            inTransaction {
                store.decide(
                    row.copy(organisationId = stranger),
                    decision(ExchangeRateToleranceStatus.APPROVED),
                )
            },
        )
    }

    @Test
    fun `every write needs the caller's transaction`() {
        val organisation = organisation("tolerance-transaction")
        assertFailsWith<IllegalStateException> { store.insert(tolerance(organisation, null, 1)) }
        val row = inTransaction { store.insert(tolerance(organisation, null, 1)) }
        assertFailsWith<IllegalStateException> { store.lockForDecision(organisation, row.id) }
        assertFailsWith<IllegalStateException> { store.lockApproved(organisation, null) }
        assertFailsWith<IllegalStateException> {
            store.decide(row, decision(ExchangeRateToleranceStatus.APPROVED))
        }
        assertFailsWith<IllegalStateException> { store.retire(row, CHECKER, null) }
    }

    @Test
    fun `a decision never ends in a state that is not a decision`() {
        assertFailsWith<IllegalArgumentException> {
            ExchangeRateToleranceDecision(ExchangeRateToleranceStatus.PENDING, CHECKER, null)
        }
        assertFailsWith<IllegalArgumentException> {
            ExchangeRateToleranceDecision(ExchangeRateToleranceStatus.RETIRED, CHECKER, null)
        }
    }

    private fun organisation(label: String): UUID = fixture.createTenant(label).organisationId

    private fun <T> inTransaction(block: () -> T): T {
        val result = mutableListOf<T>()
        transactions.executeWithoutResult { result += block() }
        return result.single()
    }

    private fun tolerance(
        organisation: UUID,
        currency: String?,
        bps: Int,
        age: Int = 0,
    ) = NewExchangeRateTolerance(organisation, currency, bps, age, MAKER)

    private fun decision(status: ExchangeRateToleranceStatus) =
        ExchangeRateToleranceDecision(status, CHECKER, null)

    private companion object {
        val MAKER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val CHECKER: UUID = UUID.fromString("44444444-4444-4444-4444-444444444444")
        val SECOND_CHECKER: UUID = UUID.fromString("55555555-5555-5555-5555-555555555555")
    }
}
