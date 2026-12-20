package com.finaxis.platform.regulatory.bindings

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.regulatory.application.bindings.OrganisationRegulatoryBindingStore
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [JooqOrganisationRegulatoryBindingStore] against PostgreSQL as the application role (#512,
 * `V65`): the lifecycle writes and their conditional updates, the locking reads, the constraint
 * refusals (a second pending request, an overlapping window), and the tenant scope of every read.
 *
 * Each write runs in its own transaction, and each refusal is the only statement of its
 * transaction, since PostgreSQL aborts a transaction on its first error. Every test writes its own
 * tenant of the reserved market [RegulatoryBindingTestSupport.MARKET] and the years 2053 and later.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqOrganisationRegulatoryBindingStoreIntegrationTests(
    private val store: OrganisationRegulatoryBindingStore,
    dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val support = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `an inserted request reads back whole and is locked as the pending one`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val requester = uuidV7()

        val inserted =
            inTransaction { store.insertPending(organisation, pack, requester, null, NOW) }

        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, inserted.status)
        assertEquals(organisation, inserted.organisationId)
        assertEquals(pack, inserted.packId)
        assertNull(inserted.effectiveFrom)
        assertNull(inserted.effectiveTo)
        assertEquals(requester, inserted.requestedBy)
        assertNull(inserted.approvedBy)
        assertNull(inserted.decidedAt)
        assertEquals(0L, inserted.rowVersion)
        assertEquals(inserted, store.findById(organisation, inserted.id))
        assertEquals(inserted, inTransactionOrNull { store.lockPending(organisation) })
    }

    @Test
    fun `a second pending request is refused as pending exists`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        refused(RegulatoryBindingErrors.BINDING_PENDING_EXISTS) {
            store.insertPending(organisation, pack, uuidV7(), null, NOW)
        }
    }

    @Test
    fun `an activated binding can be ended, and the next one starts the day after`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val approver = uuidV7()
        val first =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        assertTrue(inTransaction { store.activate(first, DAY_ONE, approver, NOW) })
        val active = assertNotNull(store.findById(organisation, first.id))
        assertEquals(RegulatoryBindingStatus.ACTIVE, active.status)
        assertEquals(DAY_ONE, active.effectiveFrom)
        assertNull(active.effectiveTo)
        assertEquals(approver, active.approvedBy)
        assertEquals(NOW, active.decidedAt)
        assertEquals(1L, active.rowVersion)

        assertTrue(inTransaction { store.end(active, DAY_ONE_END, approver, NOW) })
        val ended = assertNotNull(store.findById(organisation, first.id))
        assertEquals(RegulatoryBindingStatus.ENDED, ended.status)
        assertEquals(DAY_ONE_END, ended.effectiveTo)
        assertEquals(2L, ended.rowVersion)

        val second =
            inTransaction {
                store.insertPending(organisation, pack, uuidV7(), NEXT_START, NOW)
            }
        assertTrue(inTransaction { store.activate(second, NEXT_START, approver, NOW) })
        assertEquals(
            RegulatoryBindingStatus.ACTIVE,
            assertNotNull(store.findById(organisation, second.id)).status,
        )
    }

    @Test
    fun `an overlapping activation is refused as dates overlap`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val approver = uuidV7()
        val first =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }
        assertTrue(inTransaction { store.activate(first, DAY_ONE, approver, NOW) })
        val second =
            inTransaction {
                store.insertPending(organisation, pack, uuidV7(), NEXT_START, NOW)
            }

        refused(RegulatoryBindingErrors.BINDING_DATES_OVERLAP) {
            store.activate(second, NEXT_START, approver, NOW)
        }
    }

    @Test
    fun `a conditional update matches nothing when the row version or status has moved`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val approver = uuidV7()
        val pending =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        assertFalse(
            inTransaction {
                store.activate(pending.copy(rowVersion = 7), DAY_ONE, approver, NOW)
            },
        )
        assertFalse(inTransaction { store.end(pending, DAY_ONE_END, approver, NOW) })
        assertEquals(
            RegulatoryBindingStatus.PENDING_APPROVAL,
            store.findById(organisation, pending.id)?.status,
        )

        assertTrue(inTransaction { store.activate(pending, DAY_ONE, approver, NOW) })
        val active = assertNotNull(store.findById(organisation, pending.id))
        assertFalse(
            inTransaction {
                store.end(active.copy(rowVersion = 0), DAY_ONE_END, approver, NOW)
            },
        )
        assertEquals(
            RegulatoryBindingStatus.ACTIVE,
            store.findById(organisation, pending.id)?.status,
        )
    }

    @Test
    fun `a rejection keeps its checker and reason, and a withdrawal has no checker`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val requester = uuidV7()
        val checker = uuidV7()
        val rejected =
            inTransaction { store.insertPending(organisation, pack, requester, null, NOW) }

        assertTrue(inTransaction { store.reject(rejected, checker, "Not cited", NOW) })
        val refusal = assertNotNull(store.findById(organisation, rejected.id))
        assertEquals(RegulatoryBindingStatus.REJECTED, refusal.status)
        assertEquals(checker, refusal.approvedBy)
        assertEquals(NOW, refusal.decidedAt)
        // The domain carries no reason (the store keeps it off the read model), so read it back.
        assertEquals("Not cited", decisionReasonOf(rejected.id))

        val withdrawn =
            inTransaction { store.insertPending(organisation, pack, requester, null, NOW) }
        assertTrue(inTransaction { store.withdraw(withdrawn, requester, NOW) })
        val gone = assertNotNull(store.findById(organisation, withdrawn.id))
        assertEquals(RegulatoryBindingStatus.WITHDRAWN, gone.status)
        assertNull(gone.approvedBy)
        assertEquals(NOW, gone.decidedAt)
    }

    @Test
    fun `the open active binding is the one with no end, and an ended one is not it`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val approver = uuidV7()
        val first =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }
        assertNull(inTransactionOrNull { store.lockOpenActive(organisation) })
        assertTrue(inTransaction { store.activate(first, DAY_ONE, approver, NOW) })

        assertEquals(first.id, inTransactionOrNull { store.lockOpenActive(organisation) }?.id)

        val active = assertNotNull(store.findById(organisation, first.id))
        assertTrue(inTransaction { store.end(active, DAY_ONE_END, approver, NOW) })
        assertNull(inTransactionOrNull { store.lockOpenActive(organisation) })
    }

    @Test
    fun `another tenant's binding id is not found under this tenant`() {
        val organisation = support.insertOrganisation()
        val otherOrganisation = support.insertOrganisation()
        val pack = support.insertPack()
        val binding =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        assertNull(inTransactionOrNull { store.lockById(otherOrganisation, binding.id) })
        assertNull(store.findById(otherOrganisation, binding.id))
        assertEquals(binding, inTransactionOrNull { store.lockById(organisation, binding.id) })
    }

    @Test
    fun `a rejection of a stale row version matches nothing and leaves the request pending`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val pending =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        assertFalse(
            inTransaction {
                store.reject(pending.copy(rowVersion = 7), uuidV7(), "Stale", NOW)
            },
        )
        assertEquals(
            RegulatoryBindingStatus.PENDING_APPROVAL,
            store.findById(organisation, pending.id)?.status,
        )
        assertNull(decisionReasonOf(pending.id))
    }

    @Test
    fun `a withdrawal under another tenant's id matches nothing and leaves the request pending`() {
        val organisation = support.insertOrganisation()
        val otherOrganisation = support.insertOrganisation()
        val pack = support.insertPack()
        val pending =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        assertFalse(
            inTransaction {
                store.withdraw(pending.copy(organisationId = otherOrganisation), uuidV7(), NOW)
            },
        )
        assertEquals(
            RegulatoryBindingStatus.PENDING_APPROVAL,
            store.findById(organisation, pending.id)?.status,
        )
    }

    @Test
    fun `a lifecycle write outside a transaction is refused by the store`() {
        val organisation = support.insertOrganisation()
        val pack = support.insertPack()
        val pending =
            inTransaction { store.insertPending(organisation, pack, uuidV7(), null, NOW) }

        assertFailsWith<IllegalTransactionStateException> {
            store.withdraw(pending, uuidV7(), NOW)
        }
        assertEquals(
            RegulatoryBindingStatus.PENDING_APPROVAL,
            store.findById(organisation, pending.id)?.status,
        )
    }

    /** The decision reason of binding [id], read as the owner, or null when none is stored. */
    private fun decisionReasonOf(id: UUID): String? =
        database.ownerDsl
            .select(ORGANISATION_REGULATORY_BINDING.DECISION_REASON)
            .from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ID.eq(id))
            .fetchSingle()
            .value1()

    /** Runs [block] in its own committed transaction and returns its result. */
    private fun <T> inTransaction(block: () -> T): T =
        checkNotNull(transactions.execute { block() })

    /** Runs [block] in its own committed transaction; a locking read may find nothing. */
    private fun inTransactionOrNull(
        block: () -> OrganisationRegulatoryBinding?,
    ): OrganisationRegulatoryBinding? = transactions.execute { block() }

    /** Runs [block] in its own transaction and asserts it is refused with [code]. */
    private fun refused(
        code: String,
        block: () -> Any,
    ) {
        val failure = assertFailsWith<ApplicationException> { transactions.execute { block() } }
        assertEquals(code, failure.code)
    }

    companion object {
        /** The instant every write of these tests records: a fixed whole second. */
        val NOW: Instant = Instant.parse("2053-01-01T10:00:00Z")

        /** The first day of a binding in these tests. */
        val DAY_ONE: LocalDate = LocalDate.of(2053, 1, 1)

        /** The inclusive last day of a binding that the tests end. */
        val DAY_ONE_END: LocalDate = LocalDate.of(2053, 6, 30)

        /** The first day of the binding that follows one ended on [DAY_ONE_END]. */
        val NEXT_START: LocalDate = LocalDate.of(2053, 7, 1)
    }
}
