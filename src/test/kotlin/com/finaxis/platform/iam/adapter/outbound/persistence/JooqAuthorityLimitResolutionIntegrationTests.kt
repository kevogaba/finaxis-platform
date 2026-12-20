package com.finaxis.platform.iam.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.authority.AuthorityLimitFilter
import com.finaxis.platform.iam.application.authority.AuthorityLimitListing
import com.finaxis.platform.iam.application.authority.AuthorityLimitResolutionStore
import com.finaxis.platform.iam.application.authority.AuthorityLimitStore
import com.finaxis.platform.iam.application.authority.LimitInForce
import com.finaxis.platform.iam.application.authority.LimitsInForceQuery
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The read side of the `authority_limit` store (#508, Task 4): the latest approved limit of a key,
 * the limits in force for the resolver, the held roles and the tenant's list and currency. Split
 * from [JooqAuthorityLimitStoreIntegrationTests] to keep each class within the size gate; the
 * writes and the cross-tenant write refusals stay there. Every class creates its own tenants and
 * asserts only on rows it wrote (the reserved label `AL-STORE`).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqAuthorityLimitResolutionIntegrationTests(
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
    fun `latest approved is the latest-starting approved row of the key`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val role = rows.newRole(organisation)
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = role,
                operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                amount = "100",
                from = LocalDate.of(2095, 1, 1),
                to = LocalDate.of(2095, 6, 30),
                proposedBy = proposer,
                decidedBy = approver,
            ),
        )
        val later =
            rows.approved(
                LimitRow(
                    organisation = organisation,
                    subject = role,
                    operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                    amount = "200",
                    from = LocalDate.of(2095, 7, 1),
                    to = null,
                    proposedBy = proposer,
                    decidedBy = approver,
                ),
            )

        assertEquals(later, store.latestApproved(organisation, role, APPROVE, KES)?.id)
        val locked =
            transaction.execute {
                store.lockLatestApproved(organisation, role, APPROVE, KES)
            }
        assertEquals(later, locked?.id)
        assertNull(store.latestApproved(organisation, role, REVERSE, KES))
    }

    @Test
    fun `limits in force respect the window and the status`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val user = rows.newUser()
        val heldRole = rows.newRole(organisation)
        val superseded =
            rows.approved(
                LimitRow(
                    organisation = organisation,
                    subject = user,
                    operationClass = APPROVE,
                    amount = "300",
                    from = LocalDate.of(2094, 1, 1),
                    proposedBy = proposer,
                    decidedBy = approver,
                    subjectType = AuthoritySubjectType.USER,
                ),
            )
        store.supersede(organisation, superseded, LocalDate.of(2094, 5, 31), approver)
        rows.pending(
            LimitRow(
                organisation = organisation,
                subject = user,
                operationClass = APPROVE,
                amount = "400",
                from = LocalDate.of(2094, 1, 1),
                proposedBy = proposer,
                subjectType = AuthoritySubjectType.USER,
            ),
        )
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = heldRole,
                operationClass = APPROVE,
                amount = "500",
                from = LocalDate.of(2094, 1, 1),
                proposedBy = proposer,
                decidedBy = approver,
            ),
        )

        val onLastDay = inForce(organisation, LocalDate.of(2094, 5, 31), user, listOf(heldRole))
        val dayAfter = inForce(organisation, LocalDate.of(2094, 6, 1), user, listOf(heldRole))

        assertEquals(mapOf(user to "300", heldRole to "500"), onLastDay.summary())
        assertEquals(mapOf(heldRole to "500"), dayAfter.summary())
        assertEquals(
            AuthoritySubjectType.USER,
            onLastDay.single { it.subjectKey == user }.subjectType,
        )
    }

    @Test
    fun `limits in force read only the held subjects and the requested class`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val approver = uuidV7()
        val user = rows.newUser()
        val heldRole = rows.newRole(organisation)
        val unheldRole = rows.newRole(organisation)
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = heldRole,
                operationClass = APPROVE,
                amount = "500",
                from = LocalDate.of(2094, 1, 1),
                proposedBy = proposer,
                decidedBy = approver,
            ),
        )
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = unheldRole,
                operationClass = APPROVE,
                amount = "600",
                from = LocalDate.of(2094, 1, 1),
                proposedBy = proposer,
                decidedBy = approver,
            ),
        )
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = heldRole,
                operationClass = REVERSE,
                amount = "700",
                from = LocalDate.of(2094, 1, 1),
                proposedBy = proposer,
                decidedBy = approver,
            ),
        )

        assertEquals(
            mapOf(heldRole to "500"),
            inForce(organisation, LocalDate.of(2094, 5, 31), user, listOf(heldRole)).summary(),
        )
        assertEquals(
            emptyMap(),
            inForce(organisation, LocalDate.of(2094, 5, 31), user, emptyList()).summary(),
        )
    }

    @Test
    fun `a user who holds a role only in another tenant holds no role here`() {
        val organisation = tenant()
        val other = tenant()
        val userInOther = rows.newUser()
        tenants.grantTenantPermissionsWithViews(other, userInOther, "gl_account.view")
        val roleInOther = roleOf(assignmentOf(other, userInOther, "TENANT"))

        assertEquals(setOf(roleInOther), resolution.heldRoleIds(other, userInOther, null))
        assertEquals(emptySet(), resolution.heldRoleIds(organisation, userInOther, null))
    }

    @Test
    fun `held roles follow membership, assignment, role and branch status`() {
        val organisation = tenant()
        val branch = headOffice(organisation)
        val user = rows.newUser()
        tenants.grantTenantPermissionsWithViews(organisation, user, "gl_account.view")
        tenants.grantBranchPermissionsWithViews(organisation, branch, user, "journal.view")
        val tenantAssignment = assignmentOf(organisation, user, "TENANT")
        val branchAssignment = assignmentOf(organisation, user, "BRANCH")
        val tenantRole = roleOf(tenantAssignment)
        val branchRole = roleOf(branchAssignment)

        assertEquals(
            setOf(tenantRole, branchRole),
            resolution.heldRoleIds(organisation, user, branch),
        )
        assertEquals(setOf(tenantRole), resolution.heldRoleIds(organisation, user, null))
        assertEquals(setOf(tenantRole), resolution.heldRoleIds(organisation, user, uuidV7()))

        setAssignmentStatus(branchAssignment, "INACTIVE")
        assertEquals(setOf(tenantRole), resolution.heldRoleIds(organisation, user, branch))
        setAssignmentStatus(branchAssignment, "ACTIVE")

        dsl
            .update(ROLE)
            .set(ROLE.STATUS, "DISABLED")
            .where(ROLE.ID.eq(branchRole))
            .execute()
        assertEquals(setOf(tenantRole), resolution.heldRoleIds(organisation, user, branch))
        dsl
            .update(ROLE)
            .set(ROLE.STATUS, "ACTIVE")
            .where(ROLE.ID.eq(branchRole))
            .execute()

        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "SUSPENDED")
            .where(BRANCH.ID.eq(branch))
            .execute()
        assertEquals(setOf(tenantRole), resolution.heldRoleIds(organisation, user, branch))
        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "ACTIVE")
            .where(BRANCH.ID.eq(branch))
            .execute()
        assertEquals(
            setOf(tenantRole, branchRole),
            resolution.heldRoleIds(organisation, user, branch),
        )

        setMembershipStatus(membershipOf(organisation, user), "SUSPENDED")
        assertEquals(emptySet(), resolution.heldRoleIds(organisation, user, branch))
        setMembershipStatus(membershipOf(organisation, user), "ACTIVE")

        setAssignmentStatus(tenantAssignment, "REVOKED")
        assertEquals(emptySet(), resolution.heldRoleIds(organisation, user, null))
    }

    @Test
    fun `search filters by role, user and class`() {
        val organisation = tenant()
        val proposer = rows.newUser()
        val role = rows.newRole(organisation)
        val user = rows.newUser()
        val roleApprove = rows.pending(pendingRow(organisation, role, APPROVE, proposer))
        val roleReverse = rows.pending(pendingRow(organisation, role, REVERSE, proposer))
        val userReverse =
            rows.pending(
                pendingRow(organisation, user, REVERSE, proposer, AuthoritySubjectType.USER),
            )

        assertEquals(
            setOf(roleApprove, roleReverse),
            idsOf(AuthorityLimitFilter(organisationId = organisation, roleId = role)),
        )
        assertEquals(
            setOf(userReverse),
            idsOf(AuthorityLimitFilter(organisationId = organisation, userId = user)),
        )
        assertEquals(
            setOf(roleReverse, userReverse),
            idsOf(AuthorityLimitFilter(organisationId = organisation, operationClass = REVERSE)),
        )
        assertEquals(
            setOf(roleReverse),
            idsOf(
                AuthorityLimitFilter(
                    organisationId = organisation,
                    roleId = role,
                    operationClass = REVERSE,
                ),
            ),
        )
        assertEquals(
            2L,
            listing.count(AuthorityLimitFilter(organisationId = organisation, roleId = role)),
        )
    }

    @Test
    fun `the functional currency is the tenant's base currency, and unknown for no tenant`() {
        val organisation = tenant()
        val base =
            dsl
                .select(ORGANISATION.BASE_CURRENCY_CODE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisation))
                .fetchSingle(ORGANISATION.BASE_CURRENCY_CODE)

        assertNotNull(base)
        assertEquals(base, resolution.functionalCurrencyOf(organisation))
        assertNull(resolution.functionalCurrencyOf(uuidV7()))
    }

    private fun tenant(): UUID = tenants.createActiveOrganisation("AL-STORE", rows.newUser())

    private fun headOffice(organisation: UUID): UUID =
        dsl
            .select(BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisation))
            .fetchSingle(BRANCH.ID)!!

    private fun assignmentOf(
        organisation: UUID,
        user: UUID,
        scope: String,
    ): UUID =
        dsl
            .select(USER_ROLE_ASSIGNMENT.ID)
            .from(USER_ROLE_ASSIGNMENT)
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisation))
            .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(user))
            .and(USER_ROLE_ASSIGNMENT.SCOPE_TYPE.eq(scope))
            .fetchSingle(USER_ROLE_ASSIGNMENT.ID)!!

    private fun roleOf(assignment: UUID): UUID =
        dsl
            .select(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .from(USER_ROLE_ASSIGNMENT)
            .where(USER_ROLE_ASSIGNMENT.ID.eq(assignment))
            .fetchSingle(USER_ROLE_ASSIGNMENT.ROLE_ID)!!

    private fun membershipOf(
        organisation: UUID,
        user: UUID,
    ): UUID =
        dsl
            .select(USER_ORGANISATION_MEMBERSHIP.ID)
            .from(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisation))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(user))
            .fetchSingle(USER_ORGANISATION_MEMBERSHIP.ID)!!

    private fun setAssignmentStatus(
        id: UUID,
        status: String,
    ) {
        dsl
            .update(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.STATUS, status)
            .where(USER_ROLE_ASSIGNMENT.ID.eq(id))
            .execute()
    }

    private fun setMembershipStatus(
        id: UUID,
        status: String,
    ) {
        dsl
            .update(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, status)
            .where(USER_ORGANISATION_MEMBERSHIP.ID.eq(id))
            .execute()
    }

    private fun pendingRow(
        organisation: UUID,
        subject: UUID,
        operationClass: AuthorityOperationClass,
        proposer: UUID,
        subjectType: AuthoritySubjectType = AuthoritySubjectType.ROLE,
    ) = LimitRow(
        organisation = organisation,
        subject = subject,
        operationClass = operationClass,
        amount = "50",
        from = FROM,
        proposedBy = proposer,
        subjectType = subjectType,
    )

    private fun idsOf(filter: AuthorityLimitFilter): Set<UUID> =
        listing.search(filter).map { it.id }.toSet()

    private fun inForce(
        organisation: UUID,
        onDate: LocalDate,
        user: UUID,
        roles: Collection<UUID>,
    ): List<LimitInForce> =
        resolution.limitsInForce(
            LimitsInForceQuery(organisation, APPROVE, KES, onDate, user, roles),
        )

    /** One plain amount per subject; a subject with two rows in force fails the test. */
    private fun List<LimitInForce>.summary(): Map<UUID, String> {
        val bySubject = associateBy { it.subjectKey }
        check(bySubject.size == size) { "a subject holds two limits in force" }
        return bySubject.mapValues { (_, limit) ->
            limit.maxAmount.stripTrailingZeros().toPlainString()
        }
    }

    private companion object {
        const val KES = "KES"
        val APPROVE = AuthorityOperationClass.JOURNAL_APPROVE
        val REVERSE = AuthorityOperationClass.JOURNAL_REVERSE
        val FROM: LocalDate = LocalDate.of(2095, 1, 1)
    }
}
