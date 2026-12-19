package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.bindings.OrganisationRegulatoryBindingStore
import com.finaxis.platform.regulatory.application.resolution.TenantPackBindingLookup
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [JooqTenantPackBindingLookup] against PostgreSQL as the application role (#512, ADR 0060 W3
 * step 1): which pack a tenant is bound to on a date. Both ends of a window are inclusive (ERD
 * M9). Every test writes its own tenant of the reserved market [MARKET] and the reserved year
 * 2056, and the bindings go through [OrganisationRegulatoryBindingStore], as the service will
 * write them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqTenantPackBindingLookupIntegrationTests(
    private val lookup: TenantPackBindingLookup,
    private val store: OrganisationRegulatoryBindingStore,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val support = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `the context's binding lookup is the table's implementation`() {
        assertIs<JooqTenantPackBindingLookup>(lookup)
    }

    @Test
    fun `a tenant with no binding is bound to no pack`() {
        val organisation = support.insertOrganisation(MARKET)

        assertNull(boundOn(organisation, JAN_1))
    }

    @Test
    fun `a request that is pending, rejected or withdrawn binds no pack`() {
        val pack = support.insertPack(MARKET)

        val pending = support.insertOrganisation(MARKET)
        inTransaction { store.insertPending(pending, pack, uuidV7(), JAN_1, NOW) }
        assertNull(boundOn(pending, JAN_1))

        val rejected = support.insertOrganisation(MARKET)
        val rejectedRequest =
            inTransaction { store.insertPending(rejected, pack, uuidV7(), JAN_1, NOW) }
        assertTrue(inTransaction { store.reject(rejectedRequest, uuidV7(), "Not cited", NOW) })
        assertNull(boundOn(rejected, JAN_1))

        val withdrawn = support.insertOrganisation(MARKET)
        val withdrawnRequest =
            inTransaction { store.insertPending(withdrawn, pack, uuidV7(), JAN_1, NOW) }
        assertTrue(inTransaction { store.withdraw(withdrawnRequest, uuidV7(), NOW) })
        assertNull(boundOn(withdrawn, JAN_1))
    }

    @Test
    fun `an ended binding answers on both of its inclusive ends and not after`() {
        val organisation = support.insertOrganisation(MARKET)
        val pack = support.insertPack(MARKET)
        val approver = uuidV7()
        val first = inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }
        assertTrue(inTransaction { store.activate(first, JAN_1, approver, NOW) })
        val active = checkNotNull(store.findById(organisation, first.id))
        assertTrue(inTransaction { store.end(active, MAR_31, approver, NOW) })

        assertEquals(pack, boundOn(organisation, JAN_1))
        assertEquals(pack, boundOn(organisation, MAR_31))
        assertNull(boundOn(organisation, APR_1))
    }

    @Test
    fun `a successor answers from its start, the day after the ended binding's last day`() {
        val organisation = support.insertOrganisation(MARKET)
        val first = support.insertPack(MARKET)
        val successorPack = support.insertPack(MARKET)
        val approver = uuidV7()
        val ended = inTransaction { store.insertPending(organisation, first, uuidV7(), null, NOW) }
        assertTrue(inTransaction { store.activate(ended, JAN_1, approver, NOW) })
        val active = checkNotNull(store.findById(organisation, ended.id))
        assertTrue(inTransaction { store.end(active, MAR_31, approver, NOW) })
        val successor =
            inTransaction { store.insertPending(organisation, successorPack, uuidV7(), APR_1, NOW) }
        assertTrue(inTransaction { store.activate(successor, APR_1, approver, NOW) })

        assertEquals(first, boundOn(organisation, MAR_31))
        assertEquals(successorPack, boundOn(organisation, APR_1))
        assertEquals(successorPack, boundOn(organisation, LocalDate.of(2056, 12, 31)))
    }

    @Test
    fun `a future binding answers from its start and binds no pack before it`() {
        val organisation = support.insertOrganisation(MARKET)
        val pack = support.insertPack(MARKET)
        val approver = uuidV7()
        val future = inTransaction { store.insertPending(organisation, pack, uuidV7(), JUN_1, NOW) }
        assertTrue(inTransaction { store.activate(future, JUN_1, approver, NOW) })

        assertNull(boundOn(organisation, MAY_31))
        assertEquals(pack, boundOn(organisation, JUN_1))
    }

    /** The pack [organisation] is bound to on [date], through the context's lookup. */
    private fun boundOn(
        organisation: UUID,
        date: LocalDate,
    ): UUID? = lookup.boundPackId(organisation, date)

    /** Runs [block] in its own committed transaction and returns its result. */
    private fun <T> inTransaction(block: () -> T): T =
        checkNotNull(transactions.execute { block() })

    companion object {
        /** The reserved market of every tenant and pack these tests write (never deployed). */
        const val MARKET = "XR"

        /** The instant every write of these tests records: the year before the reserved one. */
        val NOW: Instant = Instant.parse("2055-12-31T10:00:00Z")

        val JAN_1: LocalDate = LocalDate.of(2056, 1, 1)
        val MAR_31: LocalDate = LocalDate.of(2056, 3, 31)
        val APR_1: LocalDate = LocalDate.of(2056, 4, 1)
        val MAY_31: LocalDate = LocalDate.of(2056, 5, 31)
        val JUN_1: LocalDate = LocalDate.of(2056, 6, 1)
    }
}
