package com.finaxis.platform.iam.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.authority.AuthorityLimit
import com.finaxis.platform.iam.application.authority.AuthorityLimitFilter
import com.finaxis.platform.iam.application.authority.AuthorityLimitListing
import com.finaxis.platform.iam.application.authority.AuthorityLimitResolutionStore
import com.finaxis.platform.iam.application.authority.AuthorityLimitStore
import com.finaxis.platform.iam.application.authority.LimitsInForceQuery
import com.finaxis.platform.iam.application.authority.NewAuthorityLimit
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The write side of the `authority_limit` store (#508, Task 4), through the application role's
 * connection: the proposal, the decisions, the supersession, the approval statement order and the
 * refusal of another tenant's organisation id. The read side is in
 * [JooqAuthorityLimitResolutionIntegrationTests]. Every class creates its own tenants and asserts
 * only on rows it wrote (the reserved label `AL-STORE`), because `authority_limit` is
 * tenant-scoped and the database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqAuthorityLimitStoreIntegrationTests(
    private val dsl: DSLContext,
    private val store: AuthorityLimitStore,
    private val listing: AuthorityLimitListing,
    private val resolution: AuthorityLimitResolutionStore,
    transactionManager: PlatformTransactionManager,
) {
    @Autowired
    private lateinit var organisationProvisioningService: OrganisationProvisioningService

    private val transaction = TransactionTemplate(transactionManager)
    private val rows by lazy { AuthorityLimitRows(dsl) }
    private val tenants by lazy {
        TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    }

    @Test
    fun `insert returns the pending row and a second pending is a duplicate key`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val role = rows.newRole(organisation)

        val inserted = inTransaction { store.insert(newLimit(organisation, role, proposer)) }

        assertEquals(AuthorityLimitStatus.PENDING, inserted.status)
        assertEquals(proposer, inserted.proposedBy)
        assertEquals(0L, inserted.rowVersion)
        assertEquals(0, BigDecimal("100").compareTo(inserted.maxAmount))
        assertFailsWith<DuplicateKeyException> {
            inTransaction { store.insert(newLimit(organisation, role, proposer)) }
        }
    }

    @Test
    fun `decide moves only a pending row`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val pending = insertPending(organisation, proposer)

        assertTrue(
            inTransaction {
                store.decide(
                    organisation,
                    pending.id,
                    AuthorityLimitStatus.APPROVED,
                    approver,
                    null,
                )
            },
        )
        assertFalse(
            inTransaction {
                store.decide(
                    organisation,
                    pending.id,
                    AuthorityLimitStatus.REJECTED,
                    approver,
                    "Second",
                )
            },
        )

        val stored = checkNotNull(store.findById(organisation, pending.id))
        assertEquals(AuthorityLimitStatus.APPROVED, stored.status)
        assertEquals(approver, stored.decidedBy)
        assertEquals(1L, stored.rowVersion)
    }

    @Test
    fun `rejected keeps its reason`() {
        val organisation = tenant()
        val approver = uuidV7()
        val pending = insertPending(organisation, rows.newUser())

        assertTrue(
            inTransaction {
                store.decide(
                    organisation,
                    pending.id,
                    AuthorityLimitStatus.REJECTED,
                    approver,
                    "Over the branch cap",
                )
            },
        )

        val stored = checkNotNull(store.findById(organisation, pending.id))
        assertEquals(AuthorityLimitStatus.REJECTED, stored.status)
        assertEquals("Over the branch cap", stored.decisionReason)
    }

    @Test
    fun `a reason on an approval is refused by the decision reason check`() {
        val organisation = tenant()
        val pending = insertPending(organisation, rows.newUser())

        val error =
            refusedBy {
                inTransaction {
                    store.decide(
                        organisation,
                        pending.id,
                        AuthorityLimitStatus.APPROVED,
                        uuidV7(),
                        "Approved with a note",
                    )
                }
            }

        assertEquals(CHECK_VIOLATION, error.sqlState)
        assertTrue(error.message.orEmpty().contains("chk_authority_limit_decision_reason"))
        assertEquals(AuthorityLimitStatus.PENDING, store.findById(organisation, pending.id)?.status)
    }

    @Test
    fun `withdrawn is decided by the proposer only`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val pending = insertPending(organisation, proposer)
        val otherPending = insertPending(organisation, proposer)

        val error =
            refusedBy {
                inTransaction {
                    store.decide(
                        organisation,
                        otherPending.id,
                        AuthorityLimitStatus.WITHDRAWN,
                        uuidV7(),
                        null,
                    )
                }
            }
        assertEquals(CHECK_VIOLATION, error.sqlState)
        assertTrue(error.message.orEmpty().contains("chk_authority_limit_withdrawn_by_proposer"))

        assertTrue(
            inTransaction {
                store.decide(
                    organisation,
                    pending.id,
                    AuthorityLimitStatus.WITHDRAWN,
                    proposer,
                    null,
                )
            },
        )
        val withdrawn = checkNotNull(store.findById(organisation, pending.id))
        assertEquals(AuthorityLimitStatus.WITHDRAWN, withdrawn.status)
        assertEquals(proposer, withdrawn.decidedBy)
    }

    @Test
    fun `decide refuses a target that is not a decision before it reaches the database`() {
        val organisation = tenant()
        val pending = insertPending(organisation, rows.newUser())

        for (target in listOf(AuthorityLimitStatus.PENDING, AuthorityLimitStatus.SUPERSEDED)) {
            assertFailsWith<IllegalArgumentException> {
                store.decide(organisation, pending.id, target, uuidV7(), null)
            }
        }
        assertEquals(AuthorityLimitStatus.PENDING, store.findById(organisation, pending.id)?.status)
    }

    @Test
    fun `lock by id outside a transaction is refused`() {
        val organisation = tenant()
        val pending = insertPending(organisation, rows.newUser())

        assertFailsWith<IllegalStateException> { store.lockById(organisation, pending.id) }
    }

    @Test
    fun `supersede closes an approved row and refuses any other status`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val role = rows.newRole(organisation)
        val approved = approvedOn(organisation, role, proposer, approver, amount = "100")
        val pending =
            rows.pending(
                LimitRow(
                    organisation = organisation,
                    subject = role,
                    operationClass = REVERSE,
                    amount = "50",
                    from = FROM,
                    proposedBy = proposer,
                ),
            )
        val until = LocalDate.of(2095, 1, 31)

        assertTrue(inTransaction { store.supersede(organisation, approved, until, approver) })
        assertFalse(inTransaction { store.supersede(organisation, approved, until, approver) })
        assertFalse(inTransaction { store.supersede(organisation, pending, until, approver) })

        val superseded = checkNotNull(store.findById(organisation, approved))
        assertEquals(AuthorityLimitStatus.SUPERSEDED, superseded.status)
        assertEquals(until, superseded.effectiveTo)
        assertEquals(AuthorityLimitStatus.PENDING, store.findById(organisation, pending)?.status)
    }

    @Test
    fun `approval supersedes the predecessor first and succeeds on touching ranges`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val role = rows.newRole(organisation)
        val predecessor = approvedOn(organisation, role, proposer, approver, amount = "100")
        val successor = insertPendingFrom(organisation, role, proposer, SUCCESSOR_FROM)

        // The order an approval runs in: the pending row, the predecessor, supersede, then decide.
        inTransaction {
            checkNotNull(store.lockById(organisation, successor.id))
            val latest = checkNotNull(store.lockLatestApproved(organisation, role, APPROVE, KES))
            assertEquals(predecessor, latest.id)
            assertTrue(
                store.supersede(organisation, latest.id, SUCCESSOR_FROM.minusDays(1), approver),
            )
            assertTrue(
                store.decide(
                    organisation,
                    successor.id,
                    AuthorityLimitStatus.APPROVED,
                    approver,
                    null,
                ),
            )
        }

        val closed = checkNotNull(store.findById(organisation, predecessor))
        assertEquals(AuthorityLimitStatus.SUPERSEDED, closed.status)
        assertEquals(PREDECESSOR_TO, closed.effectiveTo)
        assertEquals(
            AuthorityLimitStatus.APPROVED,
            store.findById(organisation, successor.id)?.status,
        )
    }

    @Test
    fun `an approval that skips the supersede is refused by the overlap constraint`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val role = rows.newRole(organisation)
        val predecessor = approvedOn(organisation, role, proposer, approver, amount = "100")
        val successor = insertPendingFrom(organisation, role, proposer, SUCCESSOR_FROM)

        val error =
            refusedBy {
                inTransaction {
                    store.decide(
                        organisation,
                        successor.id,
                        AuthorityLimitStatus.APPROVED,
                        approver,
                        null,
                    )
                }
            }

        assertEquals(EXCLUSION_VIOLATION, error.sqlState)
        assertTrue(error.message.orEmpty().contains("ex_authority_limit_no_overlap"))
        assertEquals(
            AuthorityLimitStatus.PENDING,
            store.findById(organisation, successor.id)?.status,
        )
        val open = checkNotNull(store.findById(organisation, predecessor))
        assertEquals(AuthorityLimitStatus.APPROVED, open.status)
        assertNull(open.effectiveTo)
    }

    @Test
    fun `search pages a tenant's limits newest first and never another tenant's`() {
        val organisation = tenant()
        val other = tenant()
        val proposer = rows.newUser()
        val first = insertPending(organisation, proposer)
        val second = insertPending(organisation, proposer)
        val third = insertPending(organisation, proposer)
        insertPending(other, proposer)

        val firstPage =
            listing.search(
                AuthorityLimitFilter(organisationId = organisation, size = 2),
            )
        val secondPage =
            listing.search(AuthorityLimitFilter(organisationId = organisation, page = 1, size = 2))

        assertEquals(listOf(third.id, second.id), firstPage.map { it.id })
        assertEquals(listOf(first.id), secondPage.map { it.id })
        assertEquals(3L, listing.count(AuthorityLimitFilter(organisationId = organisation)))
        assertEquals(
            3L,
            listing.count(
                AuthorityLimitFilter(
                    organisationId = organisation,
                    status = AuthorityLimitStatus.PENDING,
                ),
            ),
        )
    }

    @Test
    fun `another tenant's organisation id reads and writes none of this tenant's limits`() {
        val organisation = tenant()
        val other = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val role = rows.newRole(organisation)
        val user = rows.newUser()
        val approved = approvedOn(organisation, role, proposer, approver, amount = "100")
        val pending =
            rows.pending(
                LimitRow(
                    organisation = organisation,
                    subject = role,
                    operationClass = REVERSE,
                    amount = "50",
                    from = FROM,
                    proposedBy = proposer,
                ),
            )
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = user,
                operationClass = APPROVE,
                amount = "300",
                from = FROM,
                proposedBy = proposer,
                decidedBy = approver,
                subjectType = AuthoritySubjectType.USER,
            ),
        )

        assertNull(store.findById(other, approved))
        assertNull(transaction.execute { store.lockById(other, approved) })
        assertNull(transaction.execute { store.lockLatestApproved(other, role, APPROVE, KES) })
        assertNull(store.latestApproved(other, role, APPROVE, KES))
        assertFalse(
            inTransaction {
                store.decide(other, pending, AuthorityLimitStatus.APPROVED, approver, null)
            },
        )
        assertFalse(
            inTransaction { store.supersede(other, approved, LocalDate.of(2095, 1, 31), approver) },
        )

        val untouched = checkNotNull(store.findById(organisation, approved))
        assertEquals(AuthorityLimitStatus.APPROVED, untouched.status)
        assertNull(untouched.effectiveTo)
        assertEquals(0L, untouched.rowVersion)
        val stillPending = checkNotNull(store.findById(organisation, pending))
        assertEquals(AuthorityLimitStatus.PENDING, stillPending.status)
        assertNull(stillPending.decidedBy)
    }

    @Test
    fun `another tenant's organisation id reads none of this tenant's limits in force`() {
        val organisation = tenant()
        val other = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val role = rows.newRole(organisation)
        val user = rows.newUser()
        approvedOn(organisation, role, proposer, approver, amount = "100")
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = user,
                operationClass = APPROVE,
                amount = "300",
                from = FROM,
                proposedBy = proposer,
                decidedBy = approver,
                subjectType = AuthoritySubjectType.USER,
            ),
        )

        val ownTenant =
            resolution.limitsInForce(
                LimitsInForceQuery(organisation, APPROVE, KES, FROM, user, listOf(role)),
            )
        assertEquals(2, ownTenant.size)
        assertEquals(
            emptyList(),
            resolution.limitsInForce(
                LimitsInForceQuery(other, APPROVE, KES, FROM, user, listOf(role)),
            ),
        )
    }

    private fun tenant(): UUID = tenants.createActiveOrganisation("AL-STORE", rows.newUser())

    private fun newLimit(
        organisation: UUID,
        role: UUID,
        proposer: UUID,
    ) = NewAuthorityLimit(
        organisationId = organisation,
        subjectType = AuthoritySubjectType.ROLE,
        roleId = role,
        userId = null,
        operationClass = APPROVE,
        currencyCode = KES,
        maxAmount = BigDecimal("100"),
        effectiveFrom = FROM,
        effectiveTo = null,
        proposedBy = proposer,
    )

    /** An APPROVED open-ended limit of [role] from [FROM], decided by [approver]. */
    private fun approvedOn(
        organisation: UUID,
        role: UUID,
        proposer: UUID,
        approver: UUID,
        amount: String,
    ): UUID =
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = role,
                operationClass = APPROVE,
                amount = amount,
                from = FROM,
                proposedBy = proposer,
                decidedBy = approver,
            ),
        )

    /** A pending proposal of a fresh role of [organisation], in its own transaction. */
    private fun insertPending(
        organisation: UUID,
        proposer: UUID,
    ): AuthorityLimit {
        val role = rows.newRole(organisation)
        return insertPendingFrom(organisation, role, proposer, FROM)
    }

    /** A pending proposal of [role] starting on [from], in its own transaction. */
    private fun insertPendingFrom(
        organisation: UUID,
        role: UUID,
        proposer: UUID,
        from: LocalDate,
    ): AuthorityLimit =
        inTransaction {
            store.insert(newLimit(organisation, role, proposer).copy(effectiveFrom = from))
        }

    /** The SQLException under the refusal [block] raises, so a test can pin its SQLSTATE. */
    private fun refusedBy(block: () -> Unit): SQLException {
        val failure = assertFailsWith<Exception> { block() }
        return generateSequence<Throwable>(failure) { it.cause.takeIf { c -> c !== it } }
            .filterIsInstance<SQLException>()
            .firstOrNull() ?: fail("no SQLException under ${failure::class.simpleName}")
    }

    private fun <T : Any> inTransaction(block: () -> T): T =
        checkNotNull(transaction.execute { block() })

    private companion object {
        const val KES = "KES"
        const val CHECK_VIOLATION = "23514"
        const val EXCLUSION_VIOLATION = "23P01"
        val APPROVE = AuthorityOperationClass.JOURNAL_APPROVE
        val REVERSE = AuthorityOperationClass.JOURNAL_REVERSE
        val FROM: LocalDate = LocalDate.of(2095, 1, 1)
        val PREDECESSOR_TO: LocalDate = LocalDate.of(2095, 6, 30)
        val SUCCESSOR_FROM: LocalDate = LocalDate.of(2095, 7, 1)
    }
}
