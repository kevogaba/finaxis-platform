package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.domain.AuthorityLimitAuditActions
import com.finaxis.platform.iam.domain.AuthorityLimitPermissions
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The proposals, withdrawals and reads of authority limits over the real stores (#508, Task 6;
 * ADR 0060 D10, K, L, M, O and P).
 *
 * Every test makes its own tenant (functional currency `KES`, business date 1 December 2094), so
 * no assertion can see another test's rows. Labels carry the reserved prefix `AL-SVC`, and every
 * username and role code carries the full UUIDv7.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// One class holds every scenario of the service over one shared scene; splitting it would copy
// the scene and its helpers, as the controller's own integration test does for the same reason.
@Suppress("LargeClass")
class AuthorityLimitServiceIntegrationTests(
    private val dsl: DSLContext,
    private val service: AuthorityLimitService,
    private val database: IsolatedPostgresDatabase,
    private val organisations: OrganisationProvisioningService,
    private val transactions: PlatformTransactionManager,
    private val store: AuthorityLimitStore,
) {
    private val fixture by lazy { TenantAdminOrganisationFixture(organisations, dsl) }

    @Test
    fun `a maker's role limit is audited without its value and logged with it`() {
        val scene = scene()

        val limit = propose(scene.caller(scene.maker), roleLimit(scene.role, amount = "250000.5"))

        assertEquals(AuthorityLimitStatus.PENDING, limit.status)
        assertEquals(scene.maker, limit.proposedBy)
        val audit = auditRows(scene.organisation, limit.id)
        assertEquals(listOf(AuthorityLimitAuditActions.PROPOSE), audit.map { it.action })
        assertEquals("SUCCESS", audit.single().outcome)
        assertEquals("HIGH", audit.single().severity)
        assertFalse(
            audit
                .single()
                .metadata
                .orEmpty()
                .contains("250000"),
        )
        assertEquals(
            listOf(
                ChangeRow("subject_type", "ADD", null, "\"ROLE\""),
                ChangeRow("role_id", "ADD", null, "\"${scene.role}\""),
                ChangeRow("operation_class", "ADD", null, "\"JOURNAL_APPROVE\""),
                ChangeRow("currency_code", "ADD", null, "\"KES\""),
                ChangeRow("max_amount", "ADD", null, "\"250000.5\""),
                ChangeRow("effective_from", "ADD", null, "\"10-12-2094\""),
                ChangeRow("status", "ADD", null, "\"PENDING\""),
            ),
            changeRows(limit.id),
        )
    }

    @Test
    fun `a user limit names its user in the change log and in the audit row`() {
        val scene = scene()

        val limit =
            propose(
                scene.caller(scene.checker),
                userLimit(scene.checker, amount = "10"),
            )

        assertEquals(AuthoritySubjectType.USER, limit.subjectType)
        assertEquals(
            ChangeRow("user_id", "ADD", null, "\"${scene.checker}\""),
            changeRows(limit.id)[1],
        )
        assertEquals(scene.checker, auditRows(scene.organisation, limit.id).single().subjectUserId)
    }

    @Test
    fun `a second pending request for the same key is refused`() {
        val scene = scene()
        propose(scene.caller(scene.maker), roleLimit(scene.role, from = D10))

        val refusal =
            assertFailsWith<ConflictException> {
                propose(scene.caller(scene.maker), roleLimit(scene.role, from = D11))
            }

        assertEquals(AuthorityLimitErrors.PENDING_EXISTS, refusal.code)
    }

    @Test
    fun `a limit in another currency than the functional one is refused`() {
        val scene = scene()

        val refusal =
            assertFailsWith<InvalidOperationException> {
                propose(scene.caller(scene.maker), roleLimit(scene.role, currency = "TZS"))
            }

        assertEquals(AuthorityLimitErrors.CURRENCY_NOT_FUNCTIONAL, refusal.code)
    }

    @Test
    fun `amount, window and start date are validated`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)

        assertRefused(AuthorityLimitErrors.AMOUNT_INVALID) {
            propose(maker, roleLimit(scene.role, amount = "-1"))
        }
        assertRefused(AuthorityLimitErrors.AMOUNT_INVALID) {
            propose(maker, roleLimit(scene.role, amount = "1.0000001"))
        }
        assertRefused(AuthorityLimitErrors.AMOUNT_INVALID) {
            propose(maker, roleLimit(scene.role, amount = "123456789012345678"))
        }
        assertRefused(AuthorityLimitErrors.WINDOW_INVALID) {
            propose(maker, roleLimit(scene.role, from = D11, to = D10))
        }
        assertRefused(AuthorityLimitErrors.EFFECTIVE_FROM_PAST) {
            propose(maker, roleLimit(scene.role, from = LocalDate.of(2094, 11, 30)))
        }
        assertEquals(
            0,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(scene.organisation).and(
                    AUDIT_EVENT.ACTION.eq(AuthorityLimitAuditActions.PROPOSE),
                ),
            ),
        )
    }

    @Test
    fun `a window date beyond year 9999 is refused before any lookup or write`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        // An unknown role: a subject lookup run first would answer not found, not the window code.
        val unknownRole = uuidV7()

        assertRefused(AuthorityLimitErrors.WINDOW_INVALID) {
            propose(maker, roleLimit(unknownRole, from = LocalDate.of(10000, 1, 1)))
        }
        assertRefused(AuthorityLimitErrors.WINDOW_INVALID) {
            propose(maker, roleLimit(scene.role, from = D10, to = LocalDate.of(10000, 1, 1)))
        }
        assertEquals(0, limitCount(scene.organisation))
        assertEquals(
            0,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(scene.organisation).and(
                    AUDIT_EVENT.ACTION.eq(AuthorityLimitAuditActions.PROPOSE),
                ),
            ),
        )
    }

    @Test
    fun `an archived role, a non-member and a mismatched subject are refused`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        val archived = newRole(scene.organisation)
        database.ownerDsl
            .update(ROLE)
            .set(ROLE.STATUS, "ARCHIVED")
            .where(ROLE.ID.eq(archived))
            .execute()
        val stranger = seedUser("AL-SVC-stranger")
        val mismatched = roleLimit(scene.role).copy(userId = scene.maker)

        assertRefused(AuthorityLimitErrors.ROLE_ARCHIVED) { propose(maker, roleLimit(archived)) }
        assertRefused(AuthorityLimitErrors.USER_NOT_MEMBER) {
            propose(maker, userLimit(stranger))
        }
        assertRefused(AuthorityLimitErrors.SUBJECT_INVALID) { propose(maker, mismatched) }
        assertFailsWith<ResourceNotFoundException> {
            propose(maker, roleLimit(uuidV7()))
        }
    }

    @Test
    fun `a member whose membership is revoked is not a subject`() {
        val scene = scene()
        val leaver = seedUser("AL-SVC-leaver")
        fixture.grantTenantAdmin(scene.organisation, leaver)
        database.ownerDsl
            .update(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, "REVOKED")
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(scene.organisation))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(leaver))
            .execute()

        assertRefused(AuthorityLimitErrors.USER_NOT_MEMBER) {
            propose(scene.caller(scene.checker), userLimit(leaver))
        }
    }

    @Test
    fun `a limit on oneself needs user assign_self and the refusal is audited`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)

        val onRole =
            assertFailsWith<MissingPermissionException> {
                propose(maker, roleLimit(scene.makerRole))
            }
        val onSelf =
            assertFailsWith<MissingPermissionException> {
                propose(maker, userLimit(scene.maker))
            }

        assertEquals(SELF_ASSIGN, onRole.permissionCode)
        assertEquals(SELF_ASSIGN, onSelf.permissionCode)
        val denied = deniedRows(scene.organisation, AuthorityLimitAuditActions.PROPOSE)
        assertEquals(2, denied.size)
        assertTrue(
            denied.all {
                it.reason == AuthorityLimitErrors.SELF_RULE && it.severity == "HIGH"
            },
        )
    }

    @Test
    fun `a refused self rule writes no limit and no configuration change`() {
        val scene = scene()
        val before = changeRowsOf(scene.organisation)

        assertFailsWith<MissingPermissionException> {
            propose(scene.caller(scene.maker), userLimit(scene.maker))
        }
        assertFailsWith<MissingPermissionException> {
            propose(scene.caller(scene.maker), roleLimit(scene.makerRole))
        }

        assertEquals(0, limitCount(scene.organisation))
        assertEquals(before, changeRowsOf(scene.organisation))
    }

    @Test
    fun `a self rule on an archived held role is the named assign_self refusal`() {
        val scene = scene()
        val held = newRole(scene.organisation)
        assignRoleTo(scene.organisation, scene.maker, held)
        database.ownerDsl
            .update(ROLE)
            .set(ROLE.STATUS, "ARCHIVED")
            .where(ROLE.ID.eq(held))
            .execute()

        val refusal =
            assertFailsWith<MissingPermissionException> {
                propose(scene.caller(scene.maker), roleLimit(held))
            }

        assertEquals(SELF_ASSIGN, refusal.permissionCode)
        val denied = deniedRows(scene.organisation, AuthorityLimitAuditActions.PROPOSE).single()
        assertEquals(AuthorityLimitErrors.SELF_RULE, denied.reason)
    }

    @Test
    fun `a proposal without authority_limit propose is refused by name before any lookup`() {
        val scene = scene()
        val reader = seedUser("AL-SVC-reader")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                propose(TenantCaller(reader, scene.organisation), roleLimit(uuidV7()))
            }

        assertEquals(AuthorityLimitPermissions.PROPOSE, refusal.permissionCode)
    }

    @Test
    fun `an act on the platform organisation is refused and recorded denied`() {
        val scene = scene()

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                propose(TenantCaller(scene.maker, PlatformOrganisation.ID), roleLimit(scene.role))
            }

        assertEquals(AuthorityLimitErrors.PLATFORM_ORGANISATION, refusal.code)
        val denied =
            deniedRows(PlatformOrganisation.ID, AuthorityLimitAuditActions.PROPOSE).single()
        assertEquals(AuthorityLimitErrors.PLATFORM_ORGANISATION, denied.reason)
    }

    @Test
    fun `a tenant with no business date takes no limit`() {
        val scene = scene()
        database.ownerDsl
            .deleteFrom(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(scene.organisation))
            .execute()

        assertRefused(AuthorityLimitErrors.BUSINESS_DATE_MISSING) {
            propose(scene.caller(scene.maker), roleLimit(scene.role))
        }
    }

    @Test
    fun `withdrawing another tenant's limit or an unknown one is not found`() {
        val scene = scene()
        val other = scene()
        val otherLimit = propose(other.caller(other.maker), roleLimit(other.role))

        assertFailsWith<ResourceNotFoundException> {
            withdraw(scene.caller(scene.maker), otherLimit.id)
        }
        assertFailsWith<ResourceNotFoundException> {
            withdraw(scene.caller(scene.maker), uuidV7())
        }
    }

    @Test
    fun `a user subject without its user id is refused as invalid`() {
        val scene = scene()

        assertRefused(AuthorityLimitErrors.SUBJECT_INVALID) {
            propose(scene.caller(scene.checker), userLimit(scene.checker).copy(userId = null))
        }
    }

    @Test
    fun `an administrator may propose a limit on oneself`() {
        val scene = scene()

        val limit = propose(scene.caller(scene.checker), userLimit(scene.checker))

        assertEquals(AuthorityLimitStatus.PENDING, limit.status)
    }

    @Test
    fun `a successor must start after the approved limit it follows`() {
        val scene = scene()
        approvedLimit(scene, from = D10)

        assertRefused(AuthorityLimitErrors.STARTS_BEFORE_PREDECESSOR) {
            propose(scene.caller(scene.maker), roleLimit(scene.role, from = D10))
        }
        assertRefused(AuthorityLimitErrors.STARTS_BEFORE_PREDECESSOR) {
            propose(scene.caller(scene.maker), roleLimit(scene.role, from = D10.minusDays(5)))
        }
        val successor = propose(scene.caller(scene.maker), roleLimit(scene.role, from = D11))
        assertEquals(AuthorityLimitStatus.PENDING, successor.status)
    }

    @Test
    fun `only the proposer withdraws, and a withdrawn proposal frees its key`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), roleLimit(scene.role))

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                withdraw(scene.caller(scene.checker), pending.id)
            }
        assertEquals(AuthorityLimitErrors.NOT_PROPOSER, refusal.code)
        assertEquals(
            1,
            deniedRows(scene.organisation, AuthorityLimitAuditActions.WITHDRAW).size,
        )

        val withdrawn = withdraw(scene.caller(scene.maker), pending.id)
        assertEquals(AuthorityLimitStatus.WITHDRAWN, withdrawn.status)
        assertEquals(
            ChangeRow("status", "MODIFY", "\"PENDING\"", "\"WITHDRAWN\""),
            changeRows(pending.id).last(),
        )
        assertRefused(AuthorityLimitErrors.NOT_PENDING) {
            withdraw(scene.caller(scene.maker), pending.id)
        }
        val again = propose(scene.caller(scene.maker), roleLimit(scene.role))
        assertEquals(AuthorityLimitStatus.PENDING, again.status)
    }

    @Test
    fun `a denied row survives the rollback of the refused act`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), roleLimit(scene.role))

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                TransactionTemplate(transactions).execute {
                    withRequestContext {
                        service.withdraw(
                            AuthorityLimitDecisionCommand(scene.caller(scene.checker), pending.id),
                        )
                    }
                }
            }

        assertEquals(AuthorityLimitErrors.NOT_PROPOSER, refusal.code)
        val denied = deniedRows(scene.organisation, AuthorityLimitAuditActions.WITHDRAW).single()
        assertEquals(AuthorityLimitErrors.NOT_PROPOSER, denied.reason)
        assertEquals(pending.id, denied.resourceId)
        assertEquals(
            AuthorityLimitStatus.PENDING,
            withRequestContext { service.get(scene.caller(scene.maker), pending.id) }.status,
        )
    }

    @Test
    fun `reads need the view and never show another tenant's limits`() {
        val scene = scene()
        val limit = propose(scene.caller(scene.maker), roleLimit(scene.role))
        val other = scene()
        val otherLimit = propose(other.caller(other.maker), roleLimit(other.role))
        val filter = AuthorityLimitFilter(organisationId = scene.organisation)

        val page = withRequestContext { service.search(scene.caller(scene.maker), filter) }
        assertEquals(1L, page.totalItems)
        assertEquals(listOf(limit.id), page.items.map { it.id })
        assertEquals(
            limit.id,
            withRequestContext { service.get(scene.caller(scene.maker), limit.id) }.id,
        )
        assertFailsWith<ResourceNotFoundException> {
            withRequestContext { service.get(scene.caller(scene.maker), otherLimit.id) }
        }

        val reader = seedUser("AL-SVC-reader")
        assertFailsWith<MissingPermissionException> {
            withRequestContext { service.search(TenantCaller(reader, scene.organisation), filter) }
        }
    }

    /** Proposes [command] as [caller], inside a request context, and returns the stored row. */
    private fun propose(
        caller: TenantCaller,
        command: ProposeAuthorityLimitCommand,
    ): AuthorityLimit =
        withRequestContext {
            service.propose(command.copy(caller = caller))
        }

    private fun withdraw(
        caller: TenantCaller,
        limitId: UUID,
    ): AuthorityLimit =
        withRequestContext {
            service.withdraw(AuthorityLimitDecisionCommand(caller, limitId))
        }

    /** A role-subject proposal of the functional currency, valid unless a test says otherwise. */
    private fun roleLimit(
        role: UUID,
        amount: String = "250000.5",
        from: LocalDate = D10,
        to: LocalDate? = null,
        currency: String = "KES",
    ): ProposeAuthorityLimitCommand =
        ProposeAuthorityLimitCommand(
            caller = placeholderCaller,
            subjectType = AuthoritySubjectType.ROLE,
            roleId = role,
            userId = null,
            operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
            currencyCode = currency,
            maxAmount = BigDecimal(amount),
            effectiveFrom = from,
            effectiveTo = to,
        )

    /** A user-subject proposal, valid unless a test says otherwise. */
    private fun userLimit(
        user: UUID,
        amount: String = "250000.5",
    ): ProposeAuthorityLimitCommand =
        roleLimit(role = uuidV7(), amount = amount).copy(
            subjectType = AuthoritySubjectType.USER,
            roleId = null,
            userId = user,
        )

    /**
     * Inserts an APPROVED limit for the role directly through the store, as the approval of a
     * predecessor would have left it, so a successor's proposal can be judged against it.
     */
    private fun approvedLimit(
        scene: Scene,
        from: LocalDate,
    ) {
        val inserted =
            store.insert(
                NewAuthorityLimit(
                    organisationId = scene.organisation,
                    subjectType = AuthoritySubjectType.ROLE,
                    roleId = scene.role,
                    userId = null,
                    operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                    currencyCode = "KES",
                    maxAmount = BigDecimal("1000"),
                    effectiveFrom = from,
                    effectiveTo = null,
                    proposedBy = scene.maker,
                ),
            )
        assertTrue(
            store.decide(
                scene.organisation,
                inserted.id,
                AuthorityLimitStatus.APPROVED,
                scene.checker,
                null,
            ),
        )
    }

    /** A tenant with a maker holding only the proposal permission, and a second administrator. */
    private fun scene(): Scene {
        val admin = fixture.createPlatformOperator("AL-SVC-admin")
        val organisation =
            withRequestContext { fixture.createActiveOrganisation("AL-SVC", admin) }
        setBusinessDate(organisation, LocalDate.of(2094, 12, 1))
        val maker = seedUser("AL-SVC-maker")
        val checker = seedUser("AL-SVC-checker")
        fixture.grantTenantPermissionsWithViews(
            organisation,
            maker,
            AuthorityLimitPermissions.PROPOSE,
        )
        fixture.grantTenantAdmin(organisation, checker)
        return Scene(
            organisation = organisation,
            maker = maker,
            checker = checker,
            role = newRole(organisation),
            makerRole = roleIdByPrefix(organisation, "TENANT_NARROW"),
        )
    }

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

    /** A fresh ACTIVE, non-system role of [organisation] with the full UUIDv7 in its code. */
    private fun newRole(organisation: UUID): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(ROLE)
            .set(ROLE.ORGANISATION_ID, organisation)
            .set(ROLE.ROLE_CODE, "AL-SVC-role-${uuidV7()}")
            .set(ROLE.ROLE_NAME, "AL-SVC role")
            .set(ROLE.SYSTEM_ROLE, false)
            .set(ROLE.STATUS, "ACTIVE")
            .set(ROLE.CREATED_AT, now)
            .set(ROLE.CREATED_BY, SystemActor.ID)
            .set(ROLE.UPDATED_AT, now)
            .set(ROLE.UPDATED_BY, SystemActor.ID)
            .returning(ROLE.ID)
            .fetchOne()
            ?.id ?: error("the role insert returned no id")
    }

    /** The role the fixture gave [organisation] for [codePrefix], whose code ends in a UUIDv7. */
    private fun roleIdByPrefix(
        organisation: UUID,
        codePrefix: String,
    ): UUID =
        requireNotNull(
            dsl
                .select(ROLE.ID)
                .from(ROLE)
                .where(ROLE.ORGANISATION_ID.eq(organisation))
                .and(ROLE.ROLE_CODE.startsWith("${codePrefix}_"))
                .fetchOne(ROLE.ID),
        ) { "the narrow role $codePrefix was not created" }

    /** Gives [user] an ACTIVE tenant-wide assignment to [role], without the role's lock. */
    private fun assignRoleTo(
        organisation: UUID,
        user: UUID,
        role: UUID,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.ID, uuidV7())
            .set(USER_ROLE_ASSIGNMENT.ORGANISATION_ID, organisation)
            .set(USER_ROLE_ASSIGNMENT.USER_ID, user)
            .set(USER_ROLE_ASSIGNMENT.ROLE_ID, role)
            .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, "TENANT")
            .set(USER_ROLE_ASSIGNMENT.STATUS, "ACTIVE")
            .set(USER_ROLE_ASSIGNMENT.ASSIGNED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.CREATED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_AT, now)
            .execute()
    }

    private fun limitCount(organisation: UUID): Int =
        dsl.fetchCount(AUTHORITY_LIMIT, AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisation))

    /** Every configuration change of [organisation], in order, for a before-and-after compare. */
    private fun changeRowsOf(organisation: UUID): List<UUID?> =
        dsl
            .select(CONFIGURATION_CHANGE.ID)
            .from(CONFIGURATION_CHANGE)
            .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(organisation))
            .orderBy(CONFIGURATION_CHANGE.ID)
            .fetch { it.value1() }

    /** A platform user holding no role and no membership until a test grants one. */
    private fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@authority-limit.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun changeRows(entityId: UUID): List<ChangeRow> =
        dsl
            .select(
                CONFIGURATION_CHANGE.COLUMN_AFFECTED,
                CONFIGURATION_CHANGE.CHANGE_KIND,
                CONFIGURATION_CHANGE.OLD_VALUE,
                CONFIGURATION_CHANGE.NEW_VALUE,
                CONFIGURATION_CHANGE.APPROVED_BY,
            ).from(CONFIGURATION_CHANGE)
            .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(entityId))
            .orderBy(CONFIGURATION_CHANGE.ID)
            .fetch { row ->
                ChangeRow(
                    column = requireNotNull(row.value1()),
                    kind = requireNotNull(row.value2()),
                    oldValue = row.value3()?.data(),
                    newValue = row.value4()?.data(),
                    approvedBy = row.value5(),
                )
            }

    /** The audit rows of one limit, read through its own tenant. */
    private fun auditRows(
        organisation: UUID,
        resourceId: UUID,
    ): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.OUTCOME,
                AUDIT_EVENT.ENTITY_ID,
                AUDIT_EVENT.SUBJECT_USER_ID,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
            .and(AUDIT_EVENT.ENTITY_ID.eq(resourceId))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch { row ->
                AuditRow(
                    action = requireNotNull(row.value1()),
                    severity = requireNotNull(row.value2()),
                    metadata = row.value3()?.data(),
                    reason = row.value4(),
                    outcome = requireNotNull(row.value5()),
                    subjectUserId = row.value7(),
                    resourceId = row.value6(),
                )
            }

    /** The refusals of [action] recorded for [organisation], whatever the limit they named. */
    private fun deniedRows(
        organisation: UUID,
        action: String,
    ): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.OUTCOME,
                AUDIT_EVENT.ENTITY_ID,
                AUDIT_EVENT.SUBJECT_USER_ID,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch { row ->
                AuditRow(
                    action = requireNotNull(row.value1()),
                    severity = requireNotNull(row.value2()),
                    metadata = row.value3()?.data(),
                    reason = row.value4(),
                    outcome = requireNotNull(row.value5()),
                    subjectUserId = row.value7(),
                    resourceId = row.value6(),
                )
            }

    private fun assertRefused(
        code: String,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<ApplicationException> { act() }
        assertEquals(code, refusal.code)
    }

    private data class Scene(
        val organisation: UUID,
        val maker: UUID,
        val checker: UUID,
        val role: UUID,
        val makerRole: UUID,
    ) {
        fun caller(actor: UUID): TenantCaller = TenantCaller(actor, organisation)
    }

    private data class ChangeRow(
        val column: String,
        val kind: String,
        val oldValue: String?,
        val newValue: String?,
        val approvedBy: UUID? = null,
    )

    private data class AuditRow(
        val action: String,
        val outcome: String,
        val severity: String,
        val metadata: String?,
        val reason: String?,
        val subjectUserId: UUID?,
        val resourceId: UUID?,
    )

    private companion object {
        val D10: LocalDate = LocalDate.of(2094, 12, 10)
        val D11: LocalDate = LocalDate.of(2094, 12, 11)
        const val SELF_ASSIGN = "user.assign_self"

        /** Replaced by each caller before the command is handed to the service. */
        val placeholderCaller =
            TenantCaller(actorId = UUID(0, 0), activeOrganisationId = UUID(0, 0))
    }
}
