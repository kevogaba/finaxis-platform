package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.ActivateBranchCommand
import com.finaxis.platform.lifecycle.application.BranchProvisioningService
import com.finaxis.platform.lifecycle.application.CreateBranchCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.SubmitBranchForApprovalCommand
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The amount resolver over the real stores (ADR 0060, W5, Q11 and D10).
 *
 * Every test makes its own tenant (functional currency `KES`) with business date [TODAY], and
 * every user is a fresh account, so nothing here depends on another test's rows. Labels carry the
 * reserved prefix `AL-RESOLVE`; the assertions name only the tenant and the actor each test made.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AuthorityLimitResolverIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val organisations: OrganisationProvisioningService,
    private val limits: AuthorityLimits,
    private val store: AuthorityLimitStore,
    transactionManager: PlatformTransactionManager,
) {
    @Autowired
    private lateinit var branchProvisioning: BranchProvisioningService

    private val fixture by lazy { TenantAdminOrganisationFixture(organisations, dsl) }
    private val rows by lazy { AuthorityLimitRows(dsl) }
    private val transaction = TransactionTemplate(transactionManager)

    @Test
    fun `a tenant with no limit answers none configured`() {
        val organisation = tenant()
        val user = actor(organisation)

        assertEquals(NONE, check(organisation, user, "1"))
    }

    @Test
    fun `a user limit overrides a higher role limit`() {
        val organisation = tenant()
        val user = actor(organisation)
        approveRole(organisation, roleOf(organisation, user), "1000")
        approveUser(organisation, user, "100")

        assertEquals(OVER, check(organisation, user, "500"))
        assertEquals(WITHIN, check(organisation, user, "100"))
        assertEquals(WITHIN, check(organisation, user, "0"))
        assertEquals(NONE, check(organisation, user, "500", operation = REVERSE))
    }

    @Test
    fun `the highest of the actor's role limits applies`() {
        val organisation = tenant()
        val user = actor(organisation)
        val low = roleOf(organisation, user)
        val high = grantTenantRole(organisation, user)
        approveRole(organisation, low, "100")
        approveRole(organisation, high, "300")

        assertEquals(WITHIN, check(organisation, user, "200"))
        assertEquals(WITHIN, check(organisation, user, "300"))
        assertEquals(OVER, check(organisation, user, "301"))
    }

    @Test
    fun `a branch role limit counts only for an act on that branch`() {
        val organisation = tenant()
        val user = newUser()
        val headOffice = headOffice(organisation)
        val otherBranch = activeBranch(organisation)
        fixture.grantBranchPermissionsWithViews(organisation, headOffice, user, VIEW)
        approveRole(organisation, roleIds(organisation, user, BRANCH_SCOPE).single(), "100")

        assertEquals(WITHIN, check(organisation, user, "50", branch = headOffice))
        assertEquals(OVER, check(organisation, user, "150", branch = headOffice))
        assertEquals(NONE, check(organisation, user, "50", branch = otherBranch))
        assertEquals(NONE, check(organisation, user, "50", branch = null))
    }

    @Test
    fun `a tenant with no business date answers none configured`() {
        val organisation = tenant()
        val user = actor(organisation)
        approveRole(organisation, roleOf(organisation, user), "100")
        database.ownerDsl
            .deleteFrom(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()

        assertEquals(NONE, check(organisation, user, "500"))
    }

    @Test
    fun `an unknown organisation is a programming error, not a currency mismatch`() {
        val user = newUser()

        val failure = assertFailsWith<IllegalArgumentException> { check(uuidV7(), user, "1") }
        assertEquals("Unknown organisation.", failure.message)
    }

    @Test
    fun `a branch role counts for nothing while its branch is suspended`() {
        val organisation = tenant()
        val user = newUser()
        val headOffice = headOffice(organisation)
        fixture.grantBranchPermissionsWithViews(organisation, headOffice, user, VIEW)
        approveRole(organisation, roleIds(organisation, user, BRANCH_SCOPE).single(), "100")
        setBranchStatus(headOffice, "SUSPENDED")
        assertEquals(NONE, check(organisation, user, "50", branch = headOffice))

        setBranchStatus(headOffice, "ACTIVE")
        assertEquals(WITHIN, check(organisation, user, "50", branch = headOffice))
    }

    @Test
    fun `a limit for another class, a future limit and a pending one do not count`() {
        val organisation = tenant()
        val reverseOnly = actor(organisation)
        approveRole(organisation, roleOf(organisation, reverseOnly), "100", REVERSE)
        val future = actor(organisation)
        approveRole(organisation, roleOf(organisation, future), "100", from = TODAY.plusDays(1))
        val pending = actor(organisation)
        rows.pending(
            LimitRow(
                organisation = organisation,
                subject = roleOf(organisation, pending),
                operationClass = APPROVE,
                amount = "100",
                from = FROM,
                proposedBy = newUser(),
            ),
        )

        assertEquals(NONE, check(organisation, reverseOnly, "500"))
        assertEquals(NONE, check(organisation, future, "500"))
        assertEquals(NONE, check(organisation, pending, "500"))
    }

    @Test
    fun `a superseded limit counts inside its closed window only`() {
        val organisation = tenant()
        val user = actor(organisation)
        val limit = approveRole(organisation, roleOf(organisation, user), "100")
        store.supersede(organisation, limit, LocalDate.of(2094, 6, 30), newUser())

        assertEquals(OVER, check(organisation, user, "500"))
        setBusinessDate(organisation, LocalDate.of(2094, 6, 30))
        assertEquals(OVER, check(organisation, user, "500"))
        setBusinessDate(organisation, LocalDate.of(2094, 7, 1))
        assertEquals(NONE, check(organisation, user, "500"))
    }

    @Test
    fun `an inactive membership, assignment or role counts for nothing`() {
        val organisation = tenant()
        val suspended = actor(organisation)
        approveRole(organisation, roleOf(organisation, suspended), "100")
        setMembershipStatus(organisation, suspended, "SUSPENDED")
        val inactive = actor(organisation)
        approveRole(organisation, roleOf(organisation, inactive), "100")
        setAssignmentStatus(organisation, inactive, "INACTIVE")
        val disabled = actor(organisation)
        approveRole(organisation, roleOf(organisation, disabled), "100")
        setRoleStatus(roleOf(organisation, disabled), "DISABLED")

        assertEquals(NONE, check(organisation, suspended, "50"))
        assertEquals(NONE, check(organisation, inactive, "50"))
        assertEquals(NONE, check(organisation, disabled, "50"))
    }

    @Test
    fun `a currency other than the functional one is a programming error`() {
        val organisation = tenant()
        val user = actor(organisation)

        assertFailsWith<IllegalArgumentException> {
            transaction.execute {
                limits.check(
                    AuthorityLimitQuery(organisation, user, null, APPROVE, BigDecimal("100"), TZS),
                )
            }
        }
    }

    @Test
    fun `a negative amount is a programming error`() {
        val organisation = tenant()
        val user = actor(organisation)

        assertFailsWith<IllegalArgumentException> { check(organisation, user, "-1") }
    }

    @Test
    fun `check outside a transaction is refused`() {
        val organisation = tenant()
        val user = actor(organisation)

        assertFailsWith<IllegalTransactionStateException> {
            limits.check(
                AuthorityLimitQuery(organisation, user, null, APPROVE, BigDecimal("1"), KES),
            )
        }
    }

    private fun tenant(): UUID {
        val organisation = fixture.createActiveOrganisation("AL-RESOLVE", newUser())
        setBusinessDate(organisation, TODAY)
        return organisation
    }

    /** A fresh user holding one TENANT-scope role with no limit yet. */
    private fun actor(organisation: UUID): UUID {
        val user = newUser()
        fixture.grantTenantPermissionsWithViews(organisation, user, VIEW)
        return user
    }

    private fun grantTenantRole(
        organisation: UUID,
        user: UUID,
    ): UUID {
        val before = roleIds(organisation, user, TENANT_SCOPE)
        fixture.grantTenantPermissionsWithViews(organisation, user, VIEW)
        return (roleIds(organisation, user, TENANT_SCOPE) - before).single()
    }

    private fun roleOf(
        organisation: UUID,
        user: UUID,
    ): UUID = roleIds(organisation, user, TENANT_SCOPE).single()

    private fun approveRole(
        organisation: UUID,
        role: UUID,
        amount: String,
        operation: AuthorityOperationClass = APPROVE,
        from: LocalDate = FROM,
    ): UUID =
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = role,
                operationClass = operation,
                amount = amount,
                from = from,
                proposedBy = newUser(),
                decidedBy = newUser(),
            ),
        )

    private fun approveUser(
        organisation: UUID,
        user: UUID,
        amount: String,
    ): UUID =
        rows.approved(
            LimitRow(
                organisation = organisation,
                subject = user,
                operationClass = APPROVE,
                amount = amount,
                from = FROM,
                proposedBy = newUser(),
                decidedBy = newUser(),
                subjectType = AuthoritySubjectType.USER,
            ),
        )

    private fun check(
        organisation: UUID,
        user: UUID,
        amount: String,
        branch: UUID? = null,
        operation: AuthorityOperationClass = APPROVE,
    ): AuthorityLimitOutcome =
        checkNotNull(
            transaction.execute {
                limits.check(
                    AuthorityLimitQuery(
                        organisationId = organisation,
                        actorId = user,
                        branchId = branch,
                        operationClass = operation,
                        amount = BigDecimal(amount),
                        currencyCode = KES,
                    ),
                )
            },
        )

    /** A second ACTIVE branch of [organisation], made through the real provisioning path. */
    private fun activeBranch(organisation: UUID): UUID {
        val maker = newUser()
        val checker = newUser()
        fixture.grantTenantAdmin(organisation, maker)
        fixture.grantTenantAdmin(organisation, checker)
        return withRequestContext {
            val branchId =
                branchProvisioning
                    .createDraft(
                        CreateBranchCommand(
                            organisationId = organisation,
                            branchCode = "al-resolve-${uuidV7()}",
                            branchName = "AL-RESOLVE branch",
                            branchType = "SERVICE",
                            timezone = "Africa/Nairobi",
                            requestedBy = maker,
                        ),
                    ).branchId
            branchProvisioning.submitForApproval(
                SubmitBranchForApprovalCommand(
                    organisationId = organisation,
                    branchId = branchId,
                    actorId = maker,
                    requestId = uuidV7(),
                ),
            )
            branchProvisioning.activate(
                ActivateBranchCommand(
                    organisationId = organisation,
                    branchId = branchId,
                    actorId = checker,
                    requestId = uuidV7(),
                ),
            )
            branchId
        }
    }

    private fun newUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "AL-RESOLVE-user-$id")
            .set(USER_ACCOUNT.EMAIL, "AL-RESOLVE-user-$id@authority-limit.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "AL-RESOLVE user")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun roleIds(
        organisation: UUID,
        user: UUID,
        scope: String,
    ): Set<UUID> =
        dsl
            .select(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .from(USER_ROLE_ASSIGNMENT)
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisation))
            .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(user))
            .and(USER_ROLE_ASSIGNMENT.SCOPE_TYPE.eq(scope))
            .fetch(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .filterNotNull()
            .toSet()

    private fun headOffice(organisation: UUID): UUID =
        dsl
            .select(BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisation))
            .fetchSingle(BRANCH.ID)!!

    private fun setBusinessDate(
        organisation: UUID,
        date: LocalDate,
    ) {
        database.ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()
    }

    private fun setBranchStatus(
        branch: UUID,
        status: String,
    ) {
        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, status)
            .where(BRANCH.ID.eq(branch))
            .execute()
    }

    private fun setMembershipStatus(
        organisation: UUID,
        user: UUID,
        status: String,
    ) {
        dsl
            .update(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, status)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisation))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(user))
            .execute()
    }

    private fun setAssignmentStatus(
        organisation: UUID,
        user: UUID,
        status: String,
    ) {
        dsl
            .update(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.STATUS, status)
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisation))
            .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(user))
            .execute()
    }

    private fun setRoleStatus(
        role: UUID,
        status: String,
    ) {
        dsl
            .update(ROLE)
            .set(ROLE.STATUS, status)
            .where(ROLE.ID.eq(role))
            .execute()
    }

    private companion object {
        const val KES = "KES"
        const val TZS = "TZS"
        const val VIEW = "authority_limit.view"
        const val TENANT_SCOPE = "TENANT"
        const val BRANCH_SCOPE = "BRANCH"
        val APPROVE = AuthorityOperationClass.JOURNAL_APPROVE
        val REVERSE = AuthorityOperationClass.JOURNAL_REVERSE
        val FROM: LocalDate = LocalDate.of(2094, 1, 1)
        val TODAY: LocalDate = LocalDate.of(2094, 6, 15)
        val WITHIN = AuthorityLimitOutcome.WITHIN
        val OVER = AuthorityLimitOutcome.OVER
        val NONE = AuthorityLimitOutcome.NONE_CONFIGURED
    }
}
